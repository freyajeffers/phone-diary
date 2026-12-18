// @ts-check
// Unit assertions for the permission-refusal path (F-002).
//
// The e2e covers the real status codes against the database; these cover the mapping that
// is easy to get wrong in isolation: which errors are refusals (403) and which are missing
// things (404), what code a refused restore-code POST redirects back with, and that the
// page itself says a plain sentence instead of the database's word. A refusal is not a
// fault, so a generic error must not be classified as one.

import assert from "node:assert/strict";
import { test } from "node:test";

import { denialKind, restoreErrorCode } from "../src/lib/access.js";
import { accessDeniedPage } from "../src/views/errors.js";
import { runWithLocale } from "../src/i18n/index.js";

test("a role refusal is a 403 and a missing device is a 404, and nothing else is", () => {
  assert.equal(denialKind({ code: "PT403", message: "FORBIDDEN" }), "forbidden");
  assert.equal(denialKind({ message: "FORBIDDEN" }), "forbidden", "the message alone is the refusal");
  assert.equal(denialKind({ code: "PT404", message: "NOT_FOUND" }), "not_found");
  assert.equal(denialKind({ message: "NOT_FOUND" }), "not_found");
  assert.equal(denialKind({ code: "PT400", message: "VALIDATION_FAILED" }), null);
  assert.equal(denialKind({ code: "50001", message: "the audit chain is unavailable" }), null);
  assert.equal(denialKind(null), null);
});

test("the restore-code redirect carries a catalog code, never the database's message", () => {
  assert.equal(restoreErrorCode({ code: "PT403", message: "FORBIDDEN" }), "restore-forbidden");
  assert.equal(restoreErrorCode({ code: "PT404", message: "NOT_FOUND" }), "restore-not-found");
  assert.equal(restoreErrorCode({ code: "PT400", message: "VALIDATION_FAILED" }), "restore-failed");
  assert.equal(restoreErrorCode(new Error("FORBIDDEN")), "restore-forbidden");
});

test("every refusal page names the record it refused and carries a way back", () => {
  const reasons = ["family", "overview", "diary", "calls", "stats", "export", "sms", "restore"];
  for (const reason of reasons) {
    const html = runWithLocale("en", () =>
      accessDeniedPage({ reason, backHref: "/f/fam1/devices/dev1", backLabel: "Back to this phone" }),
    );
    assert.match(html, /<h1>You can(?:&#39;|')t see this<\/h1>/, `${reason}: heading`);
    assert.ok(html.includes("Back to this phone"), `${reason}: no labelled way back`);
    assert.ok(html.includes("/f/fam1/devices/dev1"), `${reason}: the way back does not point at the phone`);
    assert.ok(!html.includes("FORBIDDEN"), `${reason}: leaked the database's word`);
    assert.ok(!html.includes("⟦"), `${reason}: rendered a missing catalog key`);
  }
});

test("the refusal page is translated, not just English", () => {
  const html = runWithLocale("es", () => accessDeniedPage({ reason: "sms" }));
  assert.match(html, /<h1>No puedes ver esto<\/h1>/);
  assert.ok(html.includes("espectadora"), "the Spanish page does not say the account is a viewer");
  assert.ok(!html.includes("⟦"), "the Spanish page rendered a missing key");
});