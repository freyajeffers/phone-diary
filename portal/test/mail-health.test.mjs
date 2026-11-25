import assert from "node:assert/strict";
import { beforeEach, test } from "node:test";

import {
  BROKEN_FOR_MS,
  mailLooksBroken,
  recordMailFailure,
  recordMailSuccess,
  resetMailHealth,
} from "../src/lib/mailHealth.js";

// Supabase exposes no "is SMTP configured" flag, so the portal's only evidence is the
// rejection it just received. These pin the memory: a 429 hides the form, a success
// brings it back, and the verdict expires rather than hiding email forever.
beforeEach(() => resetMailHealth());

test("a fresh process offers email sign-in", () => {
  assert.equal(mailLooksBroken(), false);
});

test("a 429 hides it", () => {
  const now = 1_000_000;
  recordMailFailure(now);
  assert.equal(mailLooksBroken(now + 1000), true);
});

test("the verdict expires instead of hiding email forever", () => {
  const now = 1_000_000;
  recordMailFailure(now);
  assert.equal(mailLooksBroken(now + BROKEN_FOR_MS - 1), true);
  assert.equal(mailLooksBroken(now + BROKEN_FOR_MS), false);
});

test("a success clears an earlier failure", () => {
  recordMailFailure(1_000_000);
  recordMailSuccess();
  assert.equal(mailLooksBroken(1_000_001), false);
});
