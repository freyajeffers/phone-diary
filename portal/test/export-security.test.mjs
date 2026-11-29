import assert from "node:assert/strict";
import test from "node:test";

import { sanitizeCell, toCsv } from "../src/lib/export.js";

// A diary row can contain text the child typed. Excel/Sheets execute a cell
// beginning with these prefixes, so an export must neutralise them before the
// RFC 4180 quoting step — and the Android exporter must produce the same bytes.
for (const payload of ["=HYPERLINK(\"http://evil\")", "+cmd", "-2+3", "@SUM(A1)", "\t=1", "\r=1"]) {
  test(`neutralises ${JSON.stringify(payload)}`, () => {
    assert.equal(sanitizeCell(payload), `'${payload}`);
  });
}

test("leading spaces do not hide a formula", () => {
  assert.equal(sanitizeCell("   =1+1"), "'   =1+1");
});

test("ordinary text and numbers are untouched", () => {
  assert.equal(sanitizeCell("Browser"), "Browser");
  assert.equal(sanitizeCell("12"), "12");
  assert.equal(sanitizeCell(null), "");
});

test("quoted output quotes the neutralised value, not the original", () => {
  const csv = toCsv([{ payload: { package_name: "=HYPERLINK(\"x\")" } }]);
  assert.match(csv, /"'=HYPERLINK\(""x""\)"/);
});
