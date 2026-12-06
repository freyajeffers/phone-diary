import assert from "node:assert/strict";
import test from "node:test";

import { devicePage, policyPage } from "../src/views.js";

// The phone acknowledges a refusal either way (`PolicyApplier.apply` acks before it
// returns), so the parent's page is the first place a bad policy becomes visible. What
// this file pins is the translation: a `reason_code` is a machine word, and the parent
// must read the action that fixes it — never the code, and never the platform's own
// exception text from a failed Device Owner hardening step.

const family = { id: "f1", name: "Household" };
const device = {
  id: "d1",
  nickname: "Child phone",
  model: "Pixel",
  policy_state: "rejected",
  last_seen_at: new Date().toISOString(),
};
const revision = {
  revision: 4,
  body: { rules: { apps: [] } },
  published_at: new Date().toISOString(),
};

const rejected = (reason_code) => ({
  revision: 4,
  result: "rejected",
  acknowledged_at: new Date().toISOString(),
  reason_code,
});

const page = (ack) =>
  devicePage({
    device,
    policy: { current_revision: 4 },
    revision,
    usageRows: [],
    commands: [],
    family,
    email: "parent@example.com",
    csrf: "csrf",
    ack,
  });

test("a signature that does not verify is explained with the fix, not the code", () => {
  const html = page(rejected("signature_invalid"));
  assert.match(html, /refused revision 4/);
  assert.match(html, /did not verify against the key this phone pinned/);
  assert.match(html, /pair the phone again/);
  assert.doesNotMatch(html, /signature_invalid/);
});

test("a signature that is not even readable is mapped too", () => {
  // `PolicyEnvelopeCheck` reports this when base64 decoding fails — a code the map did
  // not know before, so a parent read "unspecified reason" for a policy that never
  // reached the phone as a policy at all.
  const html = page(rejected("signature_not_base64"));
  assert.match(html, /could not be read/);
  assert.doesNotMatch(html, /signature_not_base64/);
});

test("a hardening failure shows its sentence and drops the platform message", () => {
  const html = page(
    rejected("hardening_failed: java.lang.SecurityException: not allowed to set restriction"),
  );
  assert.match(html, /could not switch on all of the phone-management rules/);
  assert.doesNotMatch(html, /hardening_failed/);
  assert.doesNotMatch(html, /SecurityException/);
});

test("a changed signing key names the one action that fixes it", () => {
  const html = page(rejected("key_changed"));
  assert.match(html, /pair the phone again so it accepts the new key/);
  assert.doesNotMatch(html, /key_changed/);
});

test("an unknown code still reads as a sentence, never as the identifier", () => {
  // A newer phone is allowed to know a code this portal build does not. The fallback
  // has to be a sentence, because the raw value is exactly what a parent cannot use.
  const html = page(rejected("something_new_from_a_newer_phone"));
  assert.match(html, /rejected this policy for an unspecified reason/);
  assert.doesNotMatch(html, /something_new_from_a_newer_phone/);
});

test("the policy page reads the same sentence as the device page", () => {
  const html = policyPage({
    device,
    policy: { current_revision: 4 },
    revision,
    family,
    email: "parent@example.com",
    csrf: "csrf",
    ack: rejected("hardening_failed: private_dns_apply_failed"),
  });
  assert.match(html, /could not switch on all of the phone-management rules/);
  assert.match(html, /not in force/);
  assert.doesNotMatch(html, /private_dns_apply_failed/);
});

test("an applied acknowledgement stays a confirmation, with no rejection copy", () => {
  const html = page({
    revision: 4,
    result: "applied",
    acknowledged_at: new Date().toISOString(),
    reason_code: null,
  });
  assert.match(html, /accepted revision 4/);
  assert.doesNotMatch(html, /refused/);
});
