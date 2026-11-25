import assert from "node:assert/strict";
import { test } from "node:test";

import { accountPage } from "../src/views.js";

// A Google-first parent has an address but no email credential: GoTrue built the account
// from the provider. The page has to say so and offer the link step, or "sign in with a
// link" quietly depends on a mailbox that was never confirmed here.
test("a Google-only account is told email sign-in is missing, and can add it", () => {
  const html = accountPage({ csrf: "t", email: "p@example.com", providers: ["google"], hasEmailIdentity: false });
  assert.match(html, /Google — <span class="pill active">connected/);
  assert.match(html, /Email link — <span class="pill warn">not connected/);
  assert.match(html, /Add email sign-in/);
  assert.match(html, /action="\/account\/email"/);
});

test("an emailed account is not asked to add what it has", () => {
  const html = accountPage({ csrf: "t", email: "p@example.com", providers: ["email"], hasEmailIdentity: true });
  assert.match(html, /Email link — <span class="pill active">connected/);
  assert.doesNotMatch(html, /Add email sign-in/);
  assert.match(html, /signs you in/);
});

test("passkeys are counted in words, not as 1 passkeys", () => {
  assert.match(accountPage({ csrf: "t", email: "p@example.com", passkeys: 1 }), /Passkey — /);
  assert.match(accountPage({ csrf: "t", email: "p@example.com", passkeys: 2 }), /Passkeys — /);
});
