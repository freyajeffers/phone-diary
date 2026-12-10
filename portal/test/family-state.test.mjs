import assert from "node:assert/strict";
import { test } from "node:test";

import { familyStateNotice, familyUnavailablePage } from "../src/views.js";

// Three things the schema can say about a family — active, pending_deletion, deleted — and
// the portal used to render all of them identically. A parent whose family was being
// deleted saw a working page and pressed buttons that did nothing.
test("a missing family reads as both possibilities, with a way forward", () => {
  const html = familyUnavailablePage({ email: "p@example.com", state: "missing" });
  assert.match(html, /not available to your account/);
  assert.match(html, /may have been deleted, or your access to it may have been removed/);
  assert.match(html, /href="\/start"/, "and offers somewhere to go");
});

test("a closing family says so, and distinguishes the two states", () => {
  const pending = familyUnavailablePage({ state: "pending_deletion" });
  assert.match(pending, /scheduled for deletion/);
  const gone = familyUnavailablePage({ state: "deleted" });
  assert.match(gone, /was deleted/);
});

test("an active family gets no banner", () => {
  assert.equal(familyStateNotice("active"), "");
  assert.equal(familyStateNotice(undefined), "");
});

test("a pending family warns before the buttons that no longer work", () => {
  const banner = familyStateNotice("pending_deletion");
  assert.match(banner, /scheduled for deletion/);
  assert.match(banner, /[Nn]othing new is being recorded/);
});
