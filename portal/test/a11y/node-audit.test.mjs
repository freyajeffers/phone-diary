// @ts-check
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import test from "node:test";

import { auditHtml, decodeText, formatFindings } from "./node-audit.mjs";

const SCRIPT = fileURLToPath(new URL("./run-node-audit.mjs", import.meta.url));
const BROKEN_FIXTURE = fileURLToPath(new URL("./fixtures/a11y-node-broken.html", import.meta.url));
const CLEAN_FIXTURE = fileURLToPath(new URL("./fixtures/a11y-node-clean.html", import.meta.url));

const CLEAN_PAGE = `<!doctype html>
<html lang="en">
<head><title>Clean</title></head>
<body>
  <main>
    <h1>Clean page</h1>
    <h2>Details</h2>
    <img src="phone.png" alt="Phone">
    <label for="query">Search</label>
    <input id="query" name="query">
    <input type="hidden" name="csrf" value="token">
    <button type="submit">Search</button>
    <button hidden type="button"></button>
  </main>
</body>
</html>`;

test("entity decoding is single-pass and does not double-unescape text", () => {
  assert.equal(decodeText("&amp;lt;script&amp;gt;"), "&lt;script&gt;");
  assert.equal(decodeText("&#38;lt;"), "&lt;");
  assert.equal(decodeText("&#x26;lt;"), "&lt;");
});

test("offline scanner accepts a complete document", () => {
  assert.deepEqual(auditHtml(CLEAN_PAGE, { source: "clean.html" }), []);
});

test("offline scanner reports every required structural rule", () => {
  const broken = readFileSync(BROKEN_FIXTURE, "utf8");
  const findings = auditHtml(broken, { source: "broken.html" });
  assert.deepEqual(
    [...new Set(findings.map((finding) => finding.rule))].sort(),
    ["duplicate-id", "heading-level", "missing-alt", "missing-lang", "unlabelled-control"],
  );
  const output = formatFindings(findings);
  assert.match(output, /broken\.html: missing-lang/);
  assert.match(output, /broken\.html: duplicate-id/);
  assert.match(output, /broken\.html: unlabelled-control/);
});

test("offline CLI fails deterministically for a broken fixture", () => {
  const result = spawnSync(process.execPath, [SCRIPT, "--fixture", BROKEN_FIXTURE], {
    encoding: "utf8",
    cwd: fileURLToPath(new URL("../..", import.meta.url)),
  });
  assert.equal(result.error, undefined, result.error?.message);
  assert.notEqual(result.status, 0, "a broken fixture must make a11y:node fail");
  assert.match(`${result.stdout}${result.stderr}`, /missing-lang/);
  assert.match(`${result.stdout}${result.stderr}`, /duplicate-id/);
});

test("offline CLI accepts the clean fixture without a browser", () => {
  const result = spawnSync(process.execPath, [SCRIPT, "--fixture", CLEAN_FIXTURE], {
    encoding: "utf8",
    cwd: fileURLToPath(new URL("../..", import.meta.url)),
  });
  assert.equal(result.error, undefined, result.error?.message);
  assert.equal(result.status, 0, `${result.stdout}${result.stderr}`);
  assert.equal(result.signal, null);
});
