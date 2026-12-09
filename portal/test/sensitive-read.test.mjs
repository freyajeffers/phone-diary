// The two Class D reads, pinned at the seam between the route and the audit RPC.
//
// The behaviour that matters is an ordering and a refusal: the audit entry is written
// before the content is served, and a failure to write it stops the page rather than
// letting it through unrecorded. Both live in the handlers, so both are read from there.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import { bundle, route } from "./source-bundle.mjs";

/** The handler for one route, with its comments kept — the comments state the rule. */
const handler = (path, method = "get") => route(path, method);

const diary = handler("/f/:familyId/devices/:deviceId/diary");
const exported = handler("/f/:familyId/devices/:deviceId/export");

/** Where a needle first appears, or `Infinity`. @param {string} haystack @param {string} needle */
const at = (haystack, needle) => {
  const index = haystack.indexOf(needle);
  return index === -1 ? Number.POSITIVE_INFINITY : index;
};

test("the diary is written to the audit chain before it is rendered", () => {
  const logged = at(diary, "logSensitiveRead(");
  // The last `return html(` is the page itself; earlier ones are the not-found and
  // failure branches, which serve no diary content.
  const rendered = diary.lastIndexOf("return html(");
  assert.ok(Number.isFinite(logged), "the diary handler logs the read");
  assert.ok(logged < rendered, "the entry is written before the page is composed");
});

test("the diary counts what it showed, not a constant", () => {
  const call = diary.slice(at(diary, "logSensitiveRead("), at(diary, "logSensitiveRead(") + 400);
  assert.match(call, /category: "diary"/);
  assert.match(call, /rows: search \? search\.results\.length : entries\.length/);
});

test("a diary read that cannot be recorded is not served", () => {
  assert.match(diary, /catch \{/);
  assert.match(diary, /\b503\b/, "the response is a 503, not a page with an empty notice");
  assert.match(diary, /could not be written into the family's audit log/);
});

test("the export is logged before any byte leaves, manifest included", () => {
  const logged = at(exported, "logSensitiveRead(");
  const manifestBranch = at(exported, 'c.req.query("manifest") === "1"');
  const body = at(exported, "return c.body(payload)");
  assert.ok(Number.isFinite(logged));
  assert.ok(logged < manifestBranch, "a manifest request describes the file, so it is a read too");
  assert.ok(logged < body);
});

test("the export reports the whole file, and refuses in its own language", () => {
  const call = exported.slice(at(exported, "logSensitiveRead("), at(exported, "logSensitiveRead(") + 400);
  assert.match(call, /category: "export"/);
  assert.match(call, /rows: rows\.length/);
  assert.match(exported, /AUDIT_UNAVAILABLE/);
  assert.match(exported, /\b503\b/);
});

test("neither handler can put content into the entry", () => {
  for (const [name, source] of [["diary", diary], ["export", exported]]) {
    // The call itself, from its name to its own closing brace — not the 400 characters
    // after it, which belong to whatever the handler does next.
    const call = source.match(/logSensitiveRead\(client, \{[\s\S]*?\}\);/)?.[0] ?? "";
    assert.ok(call.length > 0, `${name} calls the helper`);
    assert.ok(!/payload|search_text|message:|text:/.test(call), `${name} passes only scalars`);
  }
});

test("the query helper names the RPC and sends exactly its five arguments", () => {
  const source = readFileSync(new URL("../src/lib/queries.js", import.meta.url), "utf8");
  const start = at(source, "export async function logSensitiveRead");
  assert.ok(Number.isFinite(start));
  const helper = source.slice(start, start + 900);
  assert.match(helper, /rpc\("rpc_log_sensitive_read_v1"/);
  for (const param of ["p_family", "p_device", "p_category", "p_rows", "p_window_days"]) {
    assert.match(helper, new RegExp(param), `the helper forwards ${param}`);
  }
  assert.match(helper, /if \(error\) throw/, "a failure is thrown, which is what makes the routes fail closed");
});

test("the categories the portal asks for are the ones the server accepts", () => {
  // One closed list on the server, and the portal sends two of its three values today.
  const migration = readFileSync(
    new URL(
      "../../supabase/migrations/20261208090000_sensitive_read_auditing.sql",
      import.meta.url,
    ),
    "utf8",
  );
  assert.match(migration, /select array\['diary', 'export', 'audit'\]::text\[\]/);
  const requested = [...bundle().matchAll(/category: "(diary|export|audit)"/g)].map((m) => m[1]);
  assert.deepEqual([...new Set(requested)].sort(), ["diary", "export"]);
});
