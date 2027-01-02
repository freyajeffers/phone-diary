import assert from "node:assert/strict";
import test from "node:test";

import { deviceControlsPage, deviceLiveFragment, devicePage, deviceSettingsPage } from "../src/views.js";

// The bug this file exists for: a family published a one-minute limit, the portal said
// "policy active" and "in force", and the browser opened normally because the
// accessibility service — the only thing that can block — was switched off. The phone
// had reported `accessibility=denied` the whole time; the only sentence that mentioned
// it was attached to *collection* requirements, and this policy collected nothing, so
// nothing was said at all.

const base = (overrides = {}) => ({
  device: { id: "d1", nickname: "Freya phone", model: "Pixel 7a", policy_state: "active", last_seen_at: new Date().toISOString() },
  policy: { id: "p1", current_revision: 1, status: "active" },
  revision: {
    revision: 1,
    body: { rules: { apps: [{ package: "org.lineageos.jelly", daily_budget_seconds: 60 }] } },
    published_at: new Date().toISOString(),
    signing_key_id: "local-dev-1",
  },
  usageRows: [],
  commands: [],
  family: { id: "f1", name: "Household" },
  email: "parent@example.com",
  csrf: "csrf",
  capabilities: [],
  required: [],
  ...overrides,
});

const withAccessibility = (state) =>
  base({
    capabilities: [
      { capability: "location", state: "granted" },
      { capability: "usage_access", state: "granted" },
      { capability: "notification_access", state: "granted" },
      { capability: "accessibility", state },
    ],
  });

test("limits without the accessibility service are called out, not left to the parent to guess", () => {
  const html = devicePage(withAccessibility("denied"));
  assert.match(html, /These limits are not being enforced/);
  assert.match(html, /accessibility service is switched off/);
});

test("the warning names how many apps are waiting, so it is not an abstraction", () => {
  const html = devicePage(withAccessibility("denied"));
  assert.match(html, /One app is waiting on it/);
});

test("no warning when the service is on", () => {
  const html = devicePage(withAccessibility("granted"));
  assert.doesNotMatch(html, /These limits are not being enforced/);
});

test("no warning when there are no limits to enforce", () => {
  const html = devicePage(
    base({
      revision: { revision: 1, body: { rules: { apps: [], exceptions: [] } }, published_at: new Date().toISOString(), signing_key_id: "k" },
      capabilities: [{ capability: "accessibility", state: "denied" }],
    }),
  );
  assert.doesNotMatch(html, /These limits are not being enforced/);
});

test("a phone that has reported nothing is not accused of anything", () => {
  const html = devicePage(base());
  assert.doesNotMatch(html, /These limits are not being enforced/);
});

test("a policy requiring screen, with the service off, says the diary will be incomplete", () => {
  // The enforcement warning covers app budgets; this one has to cover recording.
  // Without it a diary-only policy reads "policy active" while recording nothing,
  // because the accessibility service also delivers screen and unlock events.
  const html = devicePage(
    base({
      capabilities: [
        { capability: "location", state: "granted" },
        { capability: "usage_access", state: "granted" },
        { capability: "notification_access", state: "granted" },
        { capability: "accessibility", state: "denied" },
      ],
      required: ["usage", "screen"],
    }),
  );
  assert.match(html, /cannot collect everything your policy asks for/);
  assert.match(html, /the accessibility service is switched off/);
});

test("a capability the policy does not require is not reported as a problem", () => {
  const html = devicePage(
    base({
      capabilities: [{ capability: "accessibility", state: "denied" }],
      required: ["usage"],
    }),
  );
  assert.doesNotMatch(html, /the accessibility service is switched off/);
});

test("a phone that has never reported capabilities is not accused", () => {
  const html = devicePage(base({ capabilities: [], required: ["usage", "screen"] }));
  assert.doesNotMatch(html, /cannot collect everything your policy asks for/);
});

test("a managed phone is not offered a link to become managed again", () => {
  const html = deviceSettingsPage(
    base({
      device: { ...base().device, info: { device_owner: "true" } },
    }),
  );
  assert.match(html, /href="\/f\/f1\/devices\/d1\/owner">Management details<\/a>/);
  assert.doesNotMatch(html, /Make this phone managed/);
});

test("a managed phone exposes hardening, affiliation, and update state in its identity section", () => {
  const html = deviceSettingsPage(
    base({
      device: {
        ...base().device,
        info: {
          device_owner: "true",
          device_owner_hardening_profile: "strict",
          device_owner_affiliation_verified: "true",
          device_owner_update_outcome: "installed",
        },
      },
    }),
  );
  assert.match(html, /Device Owner hardening/);
  assert.match(html, /strict/);
  assert.match(html, /Device Owner affiliation/);
  assert.match(html, /Device Owner update/);
});

test("a revoked phone remains readable but has no management or command controls", () => {
  const html = devicePage(
    base({
      device: {
        ...base().device,
        enrollment_state: "revoked",
        info: { device_owner: "true" },
      },
    }),
  );
  assert.match(html, /removed from the family/i);
  assert.doesNotMatch(html, /name="kind"/);
  assert.doesNotMatch(html, /name="confirmation"/);
  assert.equal(html.includes('action="/f/f1/devices/d1/remove"'), false);
});

test("a revoked phone shows pending requests without an approval form", () => {
  const html = deviceControlsPage(
    base({
      device: { ...base().device, enrollment_state: "revoked" },
      timeRequests: [{ id: "r1", package_name: "com.example.app", minutes_requested: 15, note: "please" }],
    }),
  );
  assert.match(html, /cannot be answered/i);
  assert.doesNotMatch(html, /action="\/f\/f1\/time-requests\/r1"/);
});

test("collection gaps use parent-facing labels and do not overstate enforcement", () => {
  const html = devicePage(
    base({
      required: ["notification_text", "screen_text", "location_precise"],
      collectionGaps: {
        required: ["notification_text", "screen_text", "location_precise"],
        consent_gaps: ["notification_text"],
        permission_gaps: [],
        unsatisfied: ["notification_text"],
        awaiting: ["screen_text"],
      },
    }),
  );
  assert.match(html, /Notification text\/content/);
  assert.match(html, /Text visible on the screen/);
  assert.match(html, /Precise location \(GPS-level detail/);
  assert.doesNotMatch(html, /notification_text|screen_text|location_precise/);
  assert.doesNotMatch(html, /The limit stays unenforced/);
});

test("permission gaps explain Android permission state rather than missing consent", () => {
  const html = devicePage(
    base({
      required: ["location_precise"],
      capabilities: [{ capability: "location_precise", state: "denied" }],
      collectionGaps: {
        required: ["location_precise"],
        consent_gaps: [],
        permission_gaps: ["location_precise"],
        unsatisfied: ["location_precise"],
        awaiting: [],
      },
    }),
  );
  assert.match(html, /Android permission|Phone Diary permissions/i);
  assert.match(html, /location permission is switched off/i);
  assert.doesNotMatch(html, /has not agreed|consent prompt/i);
});


test("collection-gap status is visibly unavailable when its RPC fails", () => {
  const html = devicePage(base({ collectionGapsUnavailable: true }));
  assert.match(html, /role="alert"/);
  assert.match(html, /could not load collection status/i);
  assert.match(html, /reload this page/i);
  assert.doesNotMatch(html, /Everything required is being collected/);
});

test("permission explanations are deduplicated when categories share one Android capability", () => {
  const html = devicePage(
    base({
      required: ["notifications", "notification_text"],
      collectionGaps: {
        required: ["notifications", "notification_text"],
        consent_gaps: [],
        permission_gaps: ["notifications", "notification_text"],
        unsatisfied: ["notifications", "notification_text"],
        awaiting: [],
      },
    }),
  );
  assert.equal((html.match(/Android notification access is not enabled for this app/g) ?? []).length, 1);
});
