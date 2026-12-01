import assert from "node:assert/strict";
import test from "node:test";

import { advancedPolicyPage, devicePage, policyPage } from "../src/views.js";
import { editorRequiredCategories, policyEditorDefaults, policyFromEditorFields } from "../src/lib/policy-editor.js";

const family = { id: "f1", name: "Household" };
const device = {
  id: "d1",
  family_id: "f1",
  nickname: "Child phone",
  model: "Pixel",
  policy_state: "active",
  last_seen_at: new Date().toISOString(),
};

const revision = (body = {}) => ({ revision: 1, body });

 test("advanced editor defaults include the consent categories without translating them", () => {
  const defaults = policyEditorDefaults({ rules: {} });
  assert.deepEqual(defaults.required, []);
  assert.equal(defaults.capture.screen_text_seconds, 10);
  assert.equal(defaults.capture.location_seconds, 900);

  const html = advancedPolicyPage({
    device, policy: { current_revision: 1 }, revision: revision({ rules: {} }),
    family, email: "parent@example.com", csrf: "csrf",
  });
  assert.doesNotMatch(html, /value="screen_text"/);
  assert.match(html, /value="collection_6"/);
  assert.match(html, /Screen text \(needs the child(?:&#39;|')s consent\)/);
  assert.doesNotMatch(html, /value="location_precise"/);
  assert.match(html, /value="collection_7"/);
  assert.match(html, /Precise location \(GPS-level; needs the child(?:&#39;|')s consent\)/);
});

test("submitted editor fields round-trip exact collection category names", () => {
  const form = new URLSearchParams();
  for (const token of ["collection_1", "collection_2", "collection_3", "collection_4", "collection_5", "collection_6", "collection_7"]) {
    form.append("require_category", token);
  }
  form.set("capture_screen_text", "30");
  form.set("capture_location_minutes", "12");
  form.append("location_provider", "gps");

  assert.deepEqual(editorRequiredCategories(form, { rules: { collection: { required: ["stale"] } } }, true), [
    "usage", "screen", "notifications", "notification_text", "location", "screen_text", "location_precise",
  ]);

  const body = policyFromEditorFields({ rules: { apps: [{ package: "com.example", daily_budget_seconds: 60 }] } }, form);
  assert.deepEqual(body.rules.collection.required, [
    "usage", "screen", "notifications", "notification_text", "location", "screen_text", "location_precise",
  ]);
  assert.equal(body.rules.capture.screen_text_seconds, 30);
  assert.equal(body.rules.capture.location_seconds, 720);
  assert.deepEqual(body.rules.capture.location_providers, ["gps"]);
  assert.deepEqual(body.rules.apps, [{ package: "com.example", daily_budget_seconds: 60 }]);
});

test("device warnings name screen text and precise location separately", () => {
  const html = devicePage({
    device,
    policy: { current_revision: 1 },
    revision: revision({ rules: { apps: [] } }),
    usageRows: [], commands: [], family, email: "parent@example.com", csrf: "csrf",
    required: ["screen_text", "location_precise"],
    capabilities: [
      { capability: "accessibility", state: "denied" },
      { capability: "location", state: "granted" },
      { capability: "location_precise", state: "denied" },
    ],
  });
  assert.match(html, /screen text — the accessibility service is switched off/);
  assert.match(html, /precise location — the location permission is switched off/);
});

test("notification collection explains both access and message text", () => {
  const html = devicePage({
    device,
    policy: { current_revision: 1 },
    revision: revision({ rules: { apps: [] } }),
    usageRows: [], commands: [], family, email: "parent@example.com", csrf: "csrf",
    required: ["notifications", "notification_text"],
    capabilities: [{ capability: "notification_access", state: "denied" }],
  });
  assert.match(html, /notifications — notification access is switched off/);
  assert.match(html, /notification text — notification access is switched off/);
});

test("a rejected acknowledgement is not presented as an active policy", () => {
  const html = policyPage({
    device,
    policy: { current_revision: 1 },
    revision: revision({ rules: { apps: [{ package: "com.example", daily_budget_seconds: 60 }] } }),
    family,
    email: "parent@example.com",
    csrf: "csrf",
    installedApps: [{ package: "com.example", label: "Example" }],
    usageOnlyApps: [],
    ack: { revision: 1, result: "rejected", acknowledged_at: new Date().toISOString(), reason_code: "invalid_policy" },
  });
  assert.doesNotMatch(html, /<span class="pill active">in force<\/span>/);
  assert.match(html, /refused|rejected/i);
});
