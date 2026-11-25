import assert from "node:assert/strict";
import { test } from "node:test";

import { accountPage } from "../src/views.js";

// GoTrue signs in by email, not by identity row: an account created by Google with no
// email identity still accepts a magic link and lands on the same user. Verified on the
// local stack — same user id before and after, identities unchanged. So there is no
// "add email sign-in" step to build, and this page must not pretend there is.
test("a Google-only account is told that a link works too, with nothing to set up", () => {
  const html = accountPage({ email: "p@example.com", providers: ["google"], hasEmailIdentity: false });
  assert.match(html, /Google — <span class="pill active">connected/);
  // "available", not "not connected": the link works for this account already.
  assert.match(html, /Email link — <span class="pill active">available/);
  assert.match(html, /also signs you in, to this same account/);
  assert.match(html, /nothing to set up/);
  assert.doesNotMatch(html, /Add email sign-in/);
  assert.doesNotMatch(html, /action="\/account\/email"/);
});

test("an emailed account is told plainly", () => {
  const html = accountPage({ email: "p@example.com", providers: ["email"], hasEmailIdentity: true });
  assert.match(html, /Email link — <span class="pill active">available/);
  assert.match(html, /A link sent to p@example\.com signs you in\./);
});

test("passkeys are counted in words, not as 1 passkeys", () => {
  assert.match(accountPage({ email: "p@example.com", passkeys: 1 }), /Passkey — /);
  assert.match(accountPage({ email: "p@example.com", passkeys: 2 }), /Passkeys — /);
  assert.match(accountPage({ email: "p@example.com", passkeys: 0 }), /Passkeys — <span class="pill warn">none yet/);
});
