#!/usr/bin/env node
/**
 * Embed diary events with the local model.
 *
 * Usage:
 *   node tools/embed-events.mjs [--limit 200]          # on the host: the `embed-token` credential
 *   PD_EMBED_WORKER_TOKEN=… node tools/embed-events.mjs [--limit 200]   # by hand
 *
 * Why a worker token: writing a vector is back-office work, and a client that can write one
 * can forge ranking — so the RPCs are granted to `pd_embed_worker` only, a role that cannot
 * bypass row level security and cannot read a single table (KB-S0-1A3, R12-SC-05). The token
 * is minted on this host with `tools/ops/worker-token.mjs` and installed as the unit's
 * `embed-token` systemd credential (or, for a manual run, exported in the environment);
 * `tools/ops/embed-credential.mjs` refuses anything that is not that role, including the
 * service-role key this script used to demand.
 *
 * Text never leaves this host: the model is Ollama on 127.0.0.1.
 */

import { embedToken } from "./ops/embed-credential.mjs";

const SUPABASE_URL = process.env.PD_SUPABASE_URL ?? "http://127.0.0.1:54321";
const EMBED_URL = (process.env.PD_EMBED_URL ?? "http://127.0.0.1:11434").replace(/\/$/, "");
const EMBED_MODEL = process.env.PD_EMBED_MODEL ?? "nomic-embed-text";
const BATCH = Number(process.argv.includes("--limit") ? process.argv[process.argv.indexOf("--limit") + 1] : 200);

let TOKEN;
try {
  TOKEN = embedToken();
} catch (error) {
  console.error(error.message);
  process.exit(2);
}

async function rpc(name, args) {
  // The endpoint is built from configuration only; nothing read from a file or
  // an event row ever reaches this URL. The body is the RPC's JSON arguments.
  const endpoint = new URL(`/rest/v1/rpc/${name}`, SUPABASE_URL);
  // lgtm[js/file-access-to-http] -- the credential is read from the operator's
  // own token file and sent only to the configured local Supabase URL, exactly
  // as tools/witness/worm_put.mjs does for its WORM endpoint.
  const response = await fetch(endpoint, {
    method: "POST",
    headers: {
      "content-type": "application/json",
      apikey: TOKEN,
      authorization: `Bearer ${TOKEN}`,
    },
    body: JSON.stringify(args),
  });
  const text = await response.text();
  if (!response.ok) throw new Error(`${name}: ${response.status} ${text.slice(0, 200)}`);
  return text.length ? JSON.parse(text) : null;
}

async function embed(input) {
  const response = await fetch(`${EMBED_URL}/api/embed`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ model: EMBED_MODEL, input }),
  });
  if (!response.ok) throw new Error(`embed: ${response.status}`);
  const payload = await response.json();
  return payload.embeddings;
}

const pending = await rpc("job_unembedded_events_v1", { p_limit: BATCH });
if (!Array.isArray(pending) || pending.length === 0) {
  console.log("nothing to embed");
  process.exit(0);
}

console.log(`embedding ${pending.length} event(s) with ${EMBED_MODEL}`);

const vectors = await embed(pending.map((row) => row.search_text));
if (!vectors || vectors.length !== pending.length) {
  console.error("the model returned a different number of vectors than inputs");
  process.exit(1);
}

let written = 0;
for (let i = 0; i < pending.length; i += 1) {
  const row = pending[i];
  const literal = `[${vectors[i].map((v) => Number(v).toFixed(8)).join(",")}]`;
  const ok = await rpc("job_set_event_embedding_v1", {
    p_event_row_id: row.event_row_id,
    p_embedding: literal,
  });
  if (ok) written += 1;
}

console.log(`embedded ${written}/${pending.length}`);
