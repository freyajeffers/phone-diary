#!/usr/bin/env node
/**
 * Retrieval benchmark for diary search: MRR@5, Hit@1, latency, and the lexical baseline.
 *
 * What it answers, and why each number is here:
 *
 *   MRR@5 / Hit@1   Did the right diary entry come back, and how near the top? Each query
 *                   has exactly one target, so a rank is a fact rather than a judgement.
 *                   The fixtures deliberately include paraphrases — "a picture of our pet"
 *                   for "took a photo of the dog" — because a benchmark of queries whose
 *                   words already appear in the answer measures nothing a LIKE could not.
 *   lexical rank    The same words searched without a vector. Printed beside the semantic
 *                   rank so the report shows what the embedding buys instead of asserting
 *                   it. A semantic result that loses to the words is a bug.
 *   p95 latency     Server-side, around the RPC, over repeated hybrid queries. It is the
 *                   plan's 250 ms ceiling; on a laptop with a small table it is a floor
 *                   guard, and `--scale` raises the table until the HNSW index is the
 *                   thing being measured rather than a sequential scan of 24 rows.
 *   total >= rows   The count in the envelope must cover the rows beside it, or the pager
 *                   cannot reach them. This is the assertion that caught `total` counting
 *                   text matches while the list returned every embedded row.
 *
 * Vectors are recorded into `search-corpus.json` from the pinned local model, so the
 * default run needs no Ollama and gives the same answer twice — a gate has to be
 * deterministic to be worth failing on. `--record` re-embeds and rewrites the fixture;
 * `--live` embeds at run time and reports the cosine drift against the recorded vectors,
 * which is how a model swap shows up as a number before it shows up as a complaint.
 *
 * Database: the local Supabase stack by default (`PD_DB_CONTAINER`, or `PD_DATABASE_URL`
 * for a remote one). Fixtures live in the same transaction as the measurement and are
 * rolled back: this script never leaves a family behind.
 *
 * Usage:
 *   node tools/eval/search-bench.mjs                      # recorded vectors, gate on
 *   node tools/eval/search-bench.mjs --scale 4000         # realistic index size
 *   node tools/eval/search-bench.mjs --record             # re-record after a model change
 *   node tools/eval/search-bench.mjs --live --no-gate     # measure the live model
 *   node tools/eval/search-bench.mjs --json out.json
 */

import { execFileSync } from "node:child_process";
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const CORPUS_PATH = join(HERE, "search-corpus.json");

const EMBED_URL = (process.env.PD_EMBED_URL ?? "http://127.0.0.1:11434").replace(/\/$/, "");
const EMBED_MODEL = process.env.PD_EMBED_MODEL ?? "nomic-embed-text";
const DIMENSIONS = 768;

/** The plan's blocking SLAs (§15.3). */
const THRESHOLDS = { mrr5: 0.85, hit1: 0.75, hybridP95Ms: 250 };

const FAMILY_ID = "c1000000-0000-4000-8000-0000000000b1";
const PARENT_ID = "b1000000-0000-4000-8000-0000000000b1";
const DEVICE_ID = "d1000000-0000-4000-8000-0000000000b1";

const argv = process.argv.slice(2);
const has = (name) => argv.includes(`--${name}`);
const value = (name, fallback) => {
  const index = argv.indexOf(`--${name}`);
  return index === -1 ? fallback : argv[index + 1];
};

const SCALE = Number(value("scale", 0));
const REPS = Number(value("reps", 5));
const JSON_OUT = value("json", null);
const RECORD = has("record");
const LIVE = has("live");
const GATE = !has("no-gate");

/** @param {string} sql @returns {any} */
function psql(sql) {
  const owner = process.env.PD_DATABASE_URL
    ? ["psql", ["-X", "-q", "-tA", "-v", "ON_ERROR_STOP=1", "-f", "-", process.env.PD_DATABASE_URL]]
    : [
        "docker",
        [
          "exec", "-i", process.env.PD_DB_CONTAINER ?? "supabase_db_phone-diary",
          "psql", "-U", process.env.PGUSER ?? "postgres", "-d", process.env.PGDATABASE ?? "postgres",
          "-X", "-q", "-tA", "-v", "ON_ERROR_STOP=1", "-f", "-",
        ],
      ];
  const [command, args] = owner;
  const out = execFileSync(command, args, { input: sql, encoding: "utf8", maxBuffer: 64 * 1024 * 1024 });
  return out.trim();
}

/** pgvector text form, matching portal/src/lib/embed.js: bracketed, fixed precision. */
function toVectorLiteral(values) {
  return `[${values.map((v) => Number(v).toFixed(8)).join(",")}]`;
}

function cosine(a, b) {
  let dot = 0;
  let na = 0;
  let nb = 0;
  for (let i = 0; i < a.length; i += 1) {
    dot += a[i] * b[i];
    na += a[i] * a[i];
    nb += b[i] * b[i];
  }
  return dot / (Math.sqrt(na) * Math.sqrt(nb));
}

/** @param {string[]} input @returns {Promise<number[][]>} */
async function embedWithModel(input) {
  // lgtm[js/file-access-to-http] -- the corpus is a checked-in benchmark fixture and this
  // request is the benchmark's explicit local-embedder boundary, not an upload endpoint.
  const response = await fetch(`${EMBED_URL}/api/embed`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ model: EMBED_MODEL, input }),
  });
  if (!response.ok) throw new Error(`embed: ${response.status} ${(await response.text()).slice(0, 200)}`);
  const payload = await response.json();
  const vectors = payload?.embeddings;
  if (!Array.isArray(vectors) || vectors.length !== input.length) {
    throw new Error(`model returned ${vectors?.length} vectors for ${input.length} inputs`);
  }
  for (const vector of vectors) {
    if (vector.length !== DIMENSIONS) throw new Error(`model returned ${vector.length} dimensions, expected ${DIMENSIONS}`);
  }
  return vectors;
}

function lit(text) {
  return `'${String(text).replace(/'/g, "''")}'`;
}

function allTexts(corpus) {
  return [...corpus.events.map((e) => e.text), ...corpus.queries.map((q) => q.q)];
}

async function record(corpus) {
  const vectors = await embedWithModel(allTexts(corpus));
  corpus.events.forEach((event, index) => {
    event.vector = vectors[index];
  });
  corpus.queries.forEach((query, index) => {
    query.vector = vectors[corpus.events.length + index];
  });
  corpus.recorded = { model: EMBED_MODEL, endpoint: EMBED_URL, dimensions: DIMENSIONS, at: new Date().toISOString() };
  writeFileSync(CORPUS_PATH, `${JSON.stringify(corpus, null, 2)}\n`);
  return corpus;
}

async function embedLive(corpus) {
  const vectors = await embedWithModel(allTexts(corpus));
  const drifts = [];
  corpus.events.forEach((event, index) => {
    if (event.vector) drifts.push({ id: event.id, cosine: cosine(event.vector, vectors[index]) });
    event.vector = vectors[index];
  });
  corpus.queries.forEach((query, index) => {
    const vector = vectors[corpus.events.length + index];
    if (query.vector) drifts.push({ id: query.q, cosine: cosine(query.vector, vector) });
    query.vector = vector;
  });
  return drifts;
}

function benchmarkSql(corpus) {
  const eventRows = corpus.events
    .map(
      (event) =>
        `(${lit(event.id)}::uuid, ${lit(event.type)}, ${lit(
          JSON.stringify({ package_name: event.package, label: event.label, text: event.text }),
        )}::jsonb)`,
    )
    .join(",\n    ");
  const embeddingRows = corpus.events
    .map((event) => `(${lit(event.id)}::uuid, ${lit(toVectorLiteral(event.vector))}::halfvec)`)
    .join(",\n    ");
  const queryRows = corpus.queries
    .map(
      (query, index) =>
        `(${index + 1}, ${lit(query.q)}, ${lit(query.target)}::uuid, ${lit(query.mode)}, ${lit(
          toVectorLiteral(query.vector),
        )}::halfvec)`,
    )
    .join(",\n    ");

  return `begin;

-- Deleted before inserting: the transaction rolls back, but a hand re-run after a crash
-- should not trip over its own family id.
delete from public.families where id = ${lit(FAMILY_ID)}::uuid;

insert into auth.users (id) values (${lit(PARENT_ID)}::uuid) on conflict do nothing;
insert into public.users (id, display_name) values (${lit(PARENT_ID)}::uuid, 'Benchmark parent')
  on conflict (id) do nothing;
insert into public.families (id, name, created_by, timezone)
  values (${lit(FAMILY_ID)}::uuid, 'Benchmark household', ${lit(PARENT_ID)}::uuid, 'UTC');
insert into public.family_memberships (family_id, user_id, role, status)
  values (${lit(FAMILY_ID)}::uuid, ${lit(PARENT_ID)}::uuid, 'owner', 'active');
insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, created_at, timezone)
  values (${lit(DEVICE_ID)}::uuid, ${lit(FAMILY_ID)}::uuid, null, 'Benchmark phone', 'k', 'fp-bench',
          'active', now(), 'UTC');

-- The consent row is not decoration: the table's own trigger strips the text key from any
-- notification whose category is not granted, so a fixture that skipped this would be
-- benchmarking a diary with nothing in it. This is the child's opt-in, the ordinary case.
insert into public.permission_consents (family_id, device_id, category, disclosure_version,
                                        enabled, source, granted_at)
  values (${lit(FAMILY_ID)}::uuid, ${lit(DEVICE_ID)}::uuid, 'notification_text', 1, true, 'settings', now()),
         (${lit(FAMILY_ID)}::uuid, ${lit(DEVICE_ID)}::uuid, 'screen_text', 1, true, 'settings', now());

create temp table bench_events (id uuid, type text, payload jsonb) on commit drop;
insert into bench_events values
    ${eventRows};

-- The hash chain is filled by the table's own trigger; these inserts are the same shape
-- the ingest path writes, so search_text and search_vector are generated the same way.
-- event_id is set to the fixture id as well: the RPC returns the phone's event id, and
-- a rank is only meaningful if the target names the thing that comes back.
insert into public.device_events (id, family_id, device_id, event_id, event_type, observed_at,
                                  recorded_at, payload, retention_expires_at)
select b.id, ${lit(FAMILY_ID)}::uuid, ${lit(DEVICE_ID)}::uuid, b.id, b.type,
       now() - (row_number() over (order by b.id) || ' minutes')::interval, now(), b.payload,
       now() + interval '2 days'
from bench_events b;

insert into public.event_embeddings (event_row_id, embedding)
select e.id, v.embedding
from (values
    ${embeddingRows}
) as v(id, embedding)
join public.device_events e on e.id = v.id;

${scaleSql()}

create temp table bench_queries (qid int, q text, target uuid, mode text, emb halfvec) on commit drop;
insert into bench_queries values
    ${queryRows};

create temp table bench_results (
  qid int, mode text, rank_pos int, lexical_rank int, returned int, total int, ms double precision[]
) on commit drop;

set local request.jwt.claims = ${lit(JSON.stringify({ sub: PARENT_ID, role: "authenticated" }))};

do $bench$
declare
  r record;
  i int;
  v jsonb;
  v_start timestamptz;
  v_ms double precision;
  v_rank int;
  v_lex int;
begin
  for r in select * from bench_queries order by qid loop
    -- One untimed call first, so the first measured query is not paying for a cold plan.
    perform public.rpc_search_events_v2(
      p_device => ${lit(DEVICE_ID)}::uuid, p_query => r.q, p_mode => r.mode,
      p_embedding => r.emb::vector, p_limit => 10);

    for i in 1..${REPS} loop
      v_start := clock_timestamp();
      v := public.rpc_search_events_v2(
        p_device => ${lit(DEVICE_ID)}::uuid, p_query => r.q, p_mode => r.mode,
        p_embedding => r.emb::vector, p_limit => 10);
      v_ms := extract(epoch from clock_timestamp() - v_start) * 1000;

      if i = 1 then
        select min(t.ord)::int into v_rank
          from jsonb_array_elements(v -> 'results') with ordinality t(el, ord)
         where (t.el ->> 'event_id')::uuid = r.target;

        -- The lexical baseline: the same words, no vector, same device. If a semantic
        -- query cannot beat this, the vector is not pulling its weight.
        select min(t.ord)::int into v_lex
          from jsonb_array_elements(
                 public.rpc_search_events_v2(
                   p_device => ${lit(DEVICE_ID)}::uuid, p_query => r.q, p_mode => 'all',
                   p_limit => 10) -> 'results') with ordinality t(el, ord)
         where (t.el ->> 'event_id')::uuid = r.target;

        insert into bench_results
        values (r.qid, r.mode, v_rank, v_lex, jsonb_array_length(v -> 'results'), (v ->> 'total')::int, array[v_ms]);
      else
        update bench_results set ms = ms || v_ms where qid = r.qid;
      end if;
    end loop;
  end loop;
end
$bench$;

select jsonb_build_object(
  'events', (select count(*) from bench_events),
  'fillers', ${SCALE},
  'embedded', (select count(*)
                 from public.event_embeddings m
                 join public.device_events e on e.id = m.event_row_id
                where e.device_id = ${lit(DEVICE_ID)}::uuid),
  'queries', (select jsonb_agg(jsonb_build_object(
                'qid', qid, 'mode', mode, 'rank', rank_pos, 'lexical_rank', lexical_rank,
                'returned', returned, 'total', total, 'ms', ms) order by qid)
                from bench_results)
)::text;

rollback;
`;
}

/**
 * Filler rows for the latency run.
 *
 * Vectors are derived from the row number rather than `random()` inside an uncorrelated
 * subquery: PostgreSQL is free to evaluate an uncorrelated subquery once, which would
 * give every filler row the same vector and quietly turn the index into a linear scan of
 * duplicates. `sin(row, dimension)` costs a few seconds at 4,000 rows and is repeatable.
 */
function scaleSql() {
  if (!(SCALE > 0)) return "";
  return `insert into public.device_events (family_id, device_id, event_id, event_type, observed_at,
                                          recorded_at, payload, retention_expires_at)
select ${lit(FAMILY_ID)}::uuid, ${lit(DEVICE_ID)}::uuid, gen_random_uuid(), 'APP_FOREGROUND_STARTED',
       now() - (n || ' minutes')::interval, now(),
       jsonb_build_object('package_name', 'com.filler.app' || (n % 50),
                          'label', 'Filler ' || (n % 50),
                          'text', 'filler sample entry number ' || n),
       now() + interval '2 days'
from generate_series(1, ${SCALE}) n;

insert into public.event_embeddings (event_row_id, embedding)
select e.id,
       (select array_agg(sin((e.n * 7 + g) * 0.37)::real) from generate_series(1, ${DIMENSIONS}) g)::vector::halfvec
from (select id, row_number() over (order by id) as n
        from public.device_events
       where device_id = ${lit(DEVICE_ID)}::uuid
         and payload ->> 'label' like 'Filler %') e;
`;
}

function percentile(values, p) {
  if (values.length === 0) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const index = Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1);
  return sorted[index];
}

/**
 * The lexical fallback, measured rather than asserted: point the portal's own embedder at
 * a closed port and require it to give up inside its search budget instead of hanging.
 */
async function fallbackProbe() {
  process.env.PD_EMBED_URL = "http://127.0.0.1:9";
  const started = Date.now();
  const { embed, EMBED_SEARCH_TIMEOUT_MS } = await import("../../portal/src/lib/embed.js");
  const vector = await embed("volcano science project");
  const elapsed = Date.now() - started;
  return {
    returnedNull: vector === null,
    elapsedMs: elapsed,
    budgetMs: EMBED_SEARCH_TIMEOUT_MS,
    withinBudget: elapsed < EMBED_SEARCH_TIMEOUT_MS + 250,
  };
}

async function main() {
  let corpus = JSON.parse(readFileSync(CORPUS_PATH, "utf8"));
  let drift = null;

  if (RECORD) {
    corpus = await record(corpus);
    console.log(`recorded ${corpus.events.length + corpus.queries.length} vectors from ${EMBED_MODEL}`);
  } else if (LIVE) {
    drift = await embedLive(corpus);
  }

  const missing = [...corpus.events, ...corpus.queries].filter((row) => !Array.isArray(row.vector));
  if (missing.length > 0) {
    console.error(`${missing.length} fixture(s) have no vector; run --record once against a reachable ${EMBED_MODEL}`);
    process.exit(2);
  }

  const raw = psql(benchmarkSql(corpus));
  const jsonLine = raw.split("\n").filter((line) => line.trim().startsWith("{")).pop();
  if (!jsonLine) throw new Error(`no JSON result from psql: ${raw.slice(0, 400)}`);
  const result = JSON.parse(jsonLine);

  const rows = result.queries;
  const ranked = rows.map((row) => ({ ...row, reciprocal: row.rank && row.rank <= 5 ? 1 / row.rank : 0 }));
  const mrr5 = ranked.reduce((sum, row) => sum + row.reciprocal, 0) / ranked.length;
  const hit1 = ranked.filter((row) => row.rank === 1).length / ranked.length;
  const hybrid = rows.filter((row) => row.mode === "hybrid");
  const hybridMs = hybrid.flatMap((row) => row.ms);
  const p95 = percentile(hybridMs, 95);
  const lexicalHit1 = ranked.filter((row) => row.lexical_rank === 1).length / ranked.length;
  const countViolations = rows.filter((row) => row.total < row.returned);

  console.log(`\n${result.events} fixture events, ${result.fillers} filler events, ${result.embedded} embedded rows`);
  console.log(`${rows.length} queries × ${REPS} runs\n`);
  console.log("  #  mode      rank  words  returned  total");
  for (const row of rows) {
    console.log(
      `  ${String(row.qid).padStart(2)}  ${row.mode.padEnd(8)}  ${String(row.rank ?? "-").padStart(4)}  ` +
        `${String(row.lexical_rank ?? "-").padStart(5)}  ${String(row.returned).padStart(8)}  ${String(row.total).padStart(5)}`,
    );
  }

  console.log(`\nMRR@5           ${mrr5.toFixed(3)}  (target >= ${THRESHOLDS.mrr5})`);
  console.log(`Hit@1           ${hit1.toFixed(3)}  (target >= ${THRESHOLDS.hit1})`);
  console.log(`lexical Hit@1   ${lexicalHit1.toFixed(3)}  (the words alone, for comparison)`);
  console.log(`hybrid p95      ${p95 === null ? "n/a" : `${p95.toFixed(2)} ms`}  (target < ${THRESHOLDS.hybridP95Ms} ms)`);

  if (drift) {
    const worst = Math.min(...drift.map((item) => item.cosine));
    const mean = drift.reduce((sum, item) => sum + item.cosine, 0) / drift.length;
    console.log(`live drift      mean cosine ${mean.toFixed(6)}, worst ${worst.toFixed(6)} against the recorded vectors`);
  }

  const fallback = await fallbackProbe();
  console.log(
    `\nfallback        embed() returned ${fallback.returnedNull ? "null" : "a vector"} after ${fallback.elapsedMs} ms ` +
      `(budget ${fallback.budgetMs} ms) — ${fallback.withinBudget && fallback.returnedNull ? "lexical search takes over" : "TOO SLOW"}`,
  );

  const failures = [];
  if (mrr5 < THRESHOLDS.mrr5) failures.push(`MRR@5 ${mrr5.toFixed(3)} < ${THRESHOLDS.mrr5}`);
  if (hit1 < THRESHOLDS.hit1) failures.push(`Hit@1 ${hit1.toFixed(3)} < ${THRESHOLDS.hit1}`);
  if (p95 !== null && p95 >= THRESHOLDS.hybridP95Ms) failures.push(`hybrid p95 ${p95.toFixed(1)} ms >= ${THRESHOLDS.hybridP95Ms} ms`);
  if (countViolations.length > 0) failures.push(`total < returned on query ${countViolations.map((row) => row.qid).join(", ")}`);
  if (!fallback.returnedNull || !fallback.withinBudget) failures.push("the embedder did not fail fast to lexical search");

  const report = {
    at: new Date().toISOString(),
    model: LIVE || RECORD ? EMBED_MODEL : corpus.recorded?.model ?? null,
    metrics: { mrr5, hit1, lexicalHit1, hybridP95Ms: p95, queries: rows.length, reps: REPS },
    thresholds: THRESHOLDS,
    fallback,
    drift,
    fixtures: { events: result.events, fillers: result.fillers, embedded: result.embedded },
    failures,
    queries: rows,
  };
  if (JSON_OUT) {
    writeFileSync(JSON_OUT, `${JSON.stringify(report, null, 2)}\n`);
    console.log(`\nreport          ${JSON_OUT}`);
  }

  if (failures.length > 0 && GATE) {
    console.log(`\nFAIL  ${failures.join("; ")}`);
    process.exit(1);
  }
  console.log(`\n${failures.length > 0 ? "FAIL (gate disabled)" : "PASS"}  retrieval meets the plan's SLAs`);
}

main().catch((error) => {
  console.error(error.stack ?? String(error));
  process.exit(2);
});
