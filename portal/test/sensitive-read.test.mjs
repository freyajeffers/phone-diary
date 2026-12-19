// The two Class D reads, pinned at the seam between the route and the server.
//
// Since KB-S0-1A3 the audit entry is not something the portal remembers to write: the reader
// RPC appends it and returns the rows in one transaction, and the API role has no SELECT on
// the tables at all. So the properties worth pinning changed shape — there is no ordering
// between two calls to check, there is only "the read that records itself" and "a page that
// is not composed when it refuses". Both are read from the handlers and the query helper,
// because that is where a future edit would break them.

import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import test from "node:test";

import { bundle, route } from "./source-bundle.mjs";

/** The handler for one route, with its comments kept — the comments state the rule. */
const handler = (path, method = "get") => route(path, method);

const diary = handler("/f/:familyId/devices/:deviceId/diary");
const exported = handler("/f/:familyId/devices/:deviceId/export");
const queries = readFileSync(new URL("../src/lib/queries.js", import.meta.url), "utf8");

/** Where a needle first appears, or `Infinity`. @param {string} haystack @param {string} needle */
const at = (haystack, needle) => {
  const index = haystack.indexOf(needle);
  return index === -1 ? Number.POSITIVE_INFINITY : index;
};

/** The body of one exported helper, from its name to the next top-level declaration. */
const helper = (name) => {
  const start = at(queries, `export async function ${name}`);
  assert.ok(Number.isFinite(start), `queries.js exports ${name}`);
  const rest = queries.slice(start + 1);
  const next = rest.search(/\nexport (async )?function /);
  return queries.slice(start, next === -1 ? undefined : start + 1 + next);
};

test("the diary is read through the audited reader, before anything is composed", () => {
  const read = at(diary, "readDiary(");
  const rendered = diary.lastIndexOf("return html(");
  assert.ok(Number.isFinite(read), "the diary handler uses the audited reader");
  assert.ok(read < rendered, "the read happens before the page is composed");
  assert.ok(!/\.from\("device_events"\)/.test(diary), "and it never selects the table itself");
});

test("the diary read is the page's first act, so nothing renders around a refusal", () => {
  // The strip above the list (week shape) must not be read before the diary: a chart with no
  // diary under it is exactly the "looks like nothing was recorded" page this refuses.
  const read = at(diary, "readDiary(");
  const week = at(diary, "deviceStats(client, device.id");
  assert.ok(read < week, "the diary is read before the seven-day strip");
  // A refusal is a 403 and an unrecorded read is a 503, but both take the page out: the
  // handler never composes the strip around a read it does not have.
  assert.match(diary, /catch \(error\) \{\s*return diaryFailure\(/, "and its failure takes the page out");
});

test("a diary read that cannot be recorded is not served", () => {
  // The handler routes every failure to diaryFailure; the 503 and the audit sentence live
  // in that helper next to it, so the assertion is on the file rather than on the handler.
  const source = readFileSync(new URL("../src/routes/device-data.js", import.meta.url), "utf8");
  assert.match(diary, /catch \(error\) \{\s*return diaryFailure\(/, "every diary read failure is routed");
  assert.match(source, /function diaryFailure\(/, "and there is one refusal path, not a copy per call site");
  assert.match(source, /503/, "the unrecorded read is still a 503, not a page with an empty notice");
  assert.match(source, /could not be written into the family's audit log/);
});

test("a search is a diary read too, and refuses the same way", () => {
  const searching = at(diary, "if (searching)");
  assert.ok(Number.isFinite(searching));
  const block = diary.slice(searching, searching + 400);
  assert.match(block, /await searchDiary\(/);
  assert.match(block, /catch \(error\) \{\s*return diaryFailure\(/, "a refused search does not fall through as a 500");
});

test("the export is one recorded read, before any byte leaves, manifest included", () => {
  const read = at(exported, "readExport(");
  const manifestBranch = at(exported, 'c.req.query("manifest") === "1"');
  const body = at(exported, "return c.body(payload)");
  assert.ok(Number.isFinite(read), "the export uses the audited reader");
  assert.ok(read < manifestBranch, "a manifest request describes the file, so it is a read too");
  assert.ok(read < body);
  assert.ok(!Number.isFinite(at(exported, "logSensitiveRead(")), "and there is no second call to log it");
});

test("the export reports the whole file, and refuses in its own language", () => {
  assert.match(exported, /AUDIT_UNAVAILABLE/);
  assert.match(exported, /\b503\b/);
  assert.match(exported, /could not be recorded in the audit log/);
});

test("the query helpers name the RPCs and throw, which is what makes the routes fail closed", () => {
  for (const [name, rpc] of [
    ["readDiary", "rpc_read_diary_v1"],
    ["readExport", "rpc_read_export_v1"],
  ]) {
    const source = helper(name);
    assert.match(source, new RegExp(`rpc\\("${rpc}"`), `${name} calls ${rpc}`);
    assert.match(source, /if \(error\) throw rpcFailure\(error\)/, `${name} throws on failure`);
  }
});

test("no Class D read goes around the reader", () => {
  // The tables have no SELECT grant for an API role any more, so a direct read here would be
  // a 500 in production rather than a quiet leak. The scan is the cheap version of that.
  const source = bundle();
  for (const table of ["device_events", "archived_device_events", "all_device_events", "comms_metadata", "context_snapshots"]) {
    assert.ok(
      !new RegExp(`\\.from\\("${table}"\\)`).test(source),
      `the portal does not select ${table} directly`,
    );
  }
});

test("the portal does not choose the audit category: the server does", () => {
  // `pd_sensitive_read_categories()` is the one closed list, and the readers name the
  // category they are. A client that could send one could label a diary read as an audit
  // read, which is why this file asserts the literal is gone rather than that it matches.
  const source = bundle();
  assert.ok(!/category:\s*"(diary|export|audit|location)"/.test(source), "no category literal in the portal");
  const migration = readFileSync(
    new URL(
      "../../supabase/migrations/20261209204000_s0_1a3_allowlists_class_d_reads_roles.sql",
      import.meta.url,
    ),
    "utf8",
  );
  assert.match(migration, /select array\['diary', 'export', 'audit', 'location'\]::text\[\]/);
  assert.match(migration, /create or replace function public\.pd_audit_sensitive_read\(/);
});

test("every reader is called with exactly the parameter names the server declares", () => {
  // PostgREST maps JSON keys to parameter names literally, so a typo here is a 404 on the
  // RPC at runtime and nothing earlier catches it. The SQL is the source of truth.
  //
  // The declaration is read from the *latest* migration that defines a function, not the
  // first: several readers (the diary among them) are redefined by later migrations, and
  // checking the base definition alone would pass while the deployed function disagrees.
  const migrationDir = new URL("../../supabase/migrations/", import.meta.url);

  /** The migration text that last defined one SQL function, or null. @param {string} name */
  const latestDefinition = (name) => {
    let newest = null;
    for (const file of readdirSync(migrationDir).filter((f) => f.endsWith(".sql")).sort()) {
      const text = readFileSync(new URL(file, migrationDir), "utf8");
      if (text.includes(`function public.${name}(`)) newest = { file, text };
    }
    assert.ok(newest, `${name} is declared in some migration`);
    return newest;
  };

  /** The declared parameter names of one SQL function. @param {string} name */
  const declared = (name) => {
    const { file, text } = latestDefinition(name);
    const start = text.indexOf(`function public.${name}(`);
    const open = text.indexOf("(", start);
    const close = text.indexOf(")", open);
    return [...text.slice(open + 1, close).matchAll(/\b(p_[a-z_]+)\s/g)].map((m) => m[1]);
  };

  for (const [helperName, rpcName] of [
    ["readDiary", "rpc_read_diary_v1"],
    ["readExport", "rpc_read_export_v1"],
  ]) {
    const sent = [...helper(helperName).matchAll(/\b(p_[a-z_]+):/g)].map((m) => m[1]).sort();
    assert.deepEqual(sent, declared(rpcName).sort(), `${helperName} and ${rpcName} agree on parameters`);
  }

  const guard = queries.slice(at(queries, "export async function latestGuardEvent"));
  const guardSent = [...guard.slice(0, 400).matchAll(/\b(p_[a-z_]+):/g)].map((m) => m[1]).sort();
  assert.deepEqual(guardSent, declared("rpc_latest_guard_event_v1").sort());
});
