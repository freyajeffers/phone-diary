// The door on notify-push: two callers, one refusal.
//
// The interesting cases are the near-misses — a prefix of the secret, the right secret in
// the wrong scheme, an empty header — because the check used to be a string comparison
// against the service key and the only way to pass it was to know that key. Now the door
// also accepts a secret that can do nothing else, and a door with two keys is a door worth
// testing.

import assert from "node:assert/strict";
import test from "node:test";

import { bearerToken, constantTimeEqual, pushCallerAllowed } from "./auth.js";

const SERVICE = "service-role-key-abcdefghijklmnop";
const HOOK = "webhook-secret-0123456789abcdef";

test("the service key still opens the door", () => {
  assert.equal(pushCallerAllowed(`Bearer ${SERVICE}`, { serviceKey: SERVICE, webhookSecret: HOOK }), true);
});

test("the host timer's secret opens it too", () => {
  assert.equal(pushCallerAllowed(`Bearer ${HOOK}`, { serviceKey: SERVICE, webhookSecret: HOOK }), true);
});

test("the scheme is case-insensitive, as HTTP says it is", () => {
  assert.equal(pushCallerAllowed(`bearer ${HOOK}`, { serviceKey: SERVICE, webhookSecret: HOOK }), true);
  assert.equal(pushCallerAllowed(`  BEARER   ${HOOK}  `, { serviceKey: SERVICE, webhookSecret: HOOK }), true);
});

test("a prefix, a suffix and a near-miss are all refusals", () => {
  for (const wrong of [HOOK.slice(0, -1), HOOK.slice(1), `${HOOK}x`, HOOK.replace("a", "b")]) {
    assert.equal(
      pushCallerAllowed(`Bearer ${wrong}`, { serviceKey: SERVICE, webhookSecret: HOOK }),
      false,
      `${wrong} must not open the door`,
    );
  }
});

test("nothing at all is a refusal, not an accident", () => {
  for (const header of [null, undefined, "", "Bearer", "Bearer ", "Basic abc", SERVICE, `Token ${HOOK}`]) {
    assert.equal(
      pushCallerAllowed(header, { serviceKey: SERVICE, webhookSecret: HOOK }),
      false,
      `${String(header)} must not open the door`,
    );
  }
});

test("an unconfigured secret is not an empty-string key", () => {
  // The failure that matters: `Deno.env.get` returns undefined for an unset variable, and a
  // check that treats "" as a match would let `Authorization: Bearer ` through.
  assert.equal(pushCallerAllowed("Bearer ", { serviceKey: SERVICE, webhookSecret: undefined }), false);
  assert.equal(pushCallerAllowed("Bearer ", { serviceKey: SERVICE, webhookSecret: "" }), false);
  assert.equal(pushCallerAllowed("Bearer ", { serviceKey: "", webhookSecret: "" }), false);
});

test("the comparison does not stop at the first different byte", () => {
  assert.equal(constantTimeEqual("abc", "abd"), false);
  assert.equal(constantTimeEqual("abc", "abc"), true);
  assert.equal(constantTimeEqual("abc", "abcd"), false);
  assert.equal(constantTimeEqual("", ""), false, "an empty secret never matches");
});

test("the token is the part after the scheme, and nothing else", () => {
  assert.equal(bearerToken(`Bearer ${HOOK}`), HOOK);
  assert.equal(bearerToken("Bearer  spaced"), "spaced");
  assert.equal(bearerToken("Bearer"), null);
  assert.equal(bearerToken(undefined), null);
});
