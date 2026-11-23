import assert from "node:assert/strict";
import test from "node:test";

import { devicePage } from "../src/views.js";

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
