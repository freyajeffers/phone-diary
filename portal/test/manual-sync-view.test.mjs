import assert from "node:assert/strict";
import test from "node:test";

import { deviceLiveFragment, devicePage } from "../src/views.js";

const base = (overrides = {}) => ({
  device: { id: "d1", nickname: "Freya phone", model: "Pixel", policy_state: "active", last_seen_at: new Date().toISOString() },
  policy: { id: "p1", current_revision: 1, status: "active" },
  revision: { revision: 1, body: { rules: { apps: [] } }, published_at: new Date().toISOString(), signing_key_id: "k" },
  usageRows: [],
  commands: [],
  family: { id: "f1", name: "Household" },
  email: "parent@example.com",
  csrf: "csrf",
  capabilities: [],
  required: [],
  ...overrides,
});

test("the device page exposes a CSRF-protected manual sync action", () => {
  const html = devicePage(base({ liveRefreshUrl: "/f/f1/devices/d1/refresh" }));
  assert.match(html, /action="\/f\/f1\/devices\/d1\/sync"/);
  assert.match(html, /name="csrf" value="csrf"/);
  assert.match(html, /Request a sync now/);
  assert.match(html, /data-refresh-url="\/f\/f1\/devices\/d1\/refresh"/);
});

// A removed phone is a historical record: the page already hides the Danger
// Zone and the other controls for it, but the sync panel was gated on the
// `readOnly` argument alone, so a revoked handset still offered "Request a
// sync now". Its POST reaches rpc_request_sync_v1, which refuses a device whose
// enrollment_state is not active with `PT409 CONFLICT_STATE`, and the parent is
// told the generic "The sync request could not be queued." Both the button and
// the form must be gone for any state the page renders read-only.
test("a removed phone is not offered a sync it can never receive", () => {
  const html = devicePage(base({ device: { ...base().device, enrollment_state: "revoked" } }));
  assert.doesNotMatch(html, /action="\/f\/f1\/devices\/d1\/sync"/);
  assert.doesNotMatch(html, /Request a sync now/);
  assert.doesNotMatch(html, /id="manual-sync-heading"/);
});

test("live refresh keeps an empty report distinct from zero activity", () => {
  const html = deviceLiveFragment({
    device: { id: "d1", nickname: "Freya phone", model: "Pixel", last_seen_at: null, policy_state: "active" },
    family: { id: "f1", name: "Household" },
    usageRows: [],
    usageStatus: "empty",
    commands: [],
  });
  assert.match(html, /No usage reported for today yet/);
  assert.doesNotMatch(html, /0 seconds|0 minutes/);
});

test("live refresh preserves unavailable usage instead of rendering an empty table", () => {
  const html = deviceLiveFragment({
    device: { id: "d1", nickname: "Freya phone", model: "Pixel", last_seen_at: null, policy_state: "active" },
    family: { id: "f1", name: "Household" },
    usageRows: [],
    usageStatus: "unavailable",
    commands: [],
  });
  assert.match(html, /Usage data is temporarily unavailable/);
  assert.match(html, /reload this page/i);
  assert.doesNotMatch(html, /No usage reported for today yet/);
});

test("live refresh labels a last reported day as stale", () => {
  const html = deviceLiveFragment({
    device: { id: "d1", nickname: "Freya phone", model: "Pixel", last_seen_at: null, policy_state: "active" },
    family: { id: "f1", name: "Household" },
    usageRows: [{ package_name: "com.example.app", foreground_seconds: 60, completeness: "reported" }],
    usageDate: "2026-12-02",
    usageIsToday: false,
    usageStatus: "stale",
    commands: [],
  });
  assert.match(html, /has not reported since/);
  assert.match(html, /Wed 2 Dec/);
});
