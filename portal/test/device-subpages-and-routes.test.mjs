// @ts-check
// Verifies the device workflow sub-page split and exposure of orphaned routes:
// - Family navigation exposes Autonomy (/autonomy) and Proof & integrity (/audit)
// - Device navigation groups workflows into Overview, Activity & Diary, Controls & Safety,
//   and Device & Danger Zone, exposing /files, /updates, /managed, and /owner
// - Overview stays focused on notices, warnings, summary + usage, and Check in now
// - Controls & Safety owns limits summary, quick commands, location, asks, and live commands
// - Device & Danger Zone owns management links, capture, codes, sneakernet, and Danger Zone

import assert from "node:assert/strict";
import test from "node:test";

import {
  deviceControlsPage,
  devicePage,
  deviceSettingsPage,
  filesPage,
  layout,
  managedPhonePage,
  deviceOwnerPage,
  updatesPage,
} from "../src/views.js";
import { route as routeSource } from "./source-bundle.mjs";

const family = { id: "fam-1", name: "Household" };
const device = {
  id: "dev-1",
  family_id: "fam-1",
  nickname: "Sam's phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: "2026-12-06T17:55:00Z",
  timezone: "America/Los_Angeles",
  info: { device_owner: "true" },
};
const base = {
  device,
  family,
  email: "parent@example.com",
  csrf: "csrf-token",
  policy: { id: "p1", current_revision: 2, status: "active" },
  revision: {
    revision: 2,
    body: { rules: { apps: [{ package: "com.example.game", daily_budget_seconds: 1800 }] } },
    published_at: "2026-12-06T17:00:00Z",
    signing_key_id: "k1",
  },
};

test("family navigation exposes Autonomy and Proof & integrity in desktop bar and mobile drawer", () => {
  for (const [currentKey, expectedHref] of [
    ["autonomy", `/f/${family.id}/autonomy`],
    ["integrity", `/f/${family.id}/audit`],
    ["audit", `/f/${family.id}/audit`],
  ]) {
    const html = layout({
      title: "Page",
      familyId: family.id,
      current: currentKey,
      body: "<h1>Page</h1>",
    });
    // Both drawer and desktop bar carry the links and mark the active destination.
    const navs = [...html.matchAll(/<nav[^>]*aria-label="Family navigation"[^>]*>([\s\S]*?)<\/nav>/g)];
    assert.equal(navs.length, 2, "desktop bar and mobile drawer both render Family navigation");
    for (const [, inner] of navs) {
      assert.match(inner, new RegExp(`href="/f/${family.id}/autonomy"`));
      assert.match(inner, new RegExp(`href="/f/${family.id}/audit"`));
      assert.match(inner, new RegExp(`href="${expectedHref}" aria-current="page"`));
    }
  }
});

test("device overview stays focused on summary, usage, warnings, and Check in now", () => {
  const html = devicePage({
    ...base,
    usageRows: [{ package: "com.example.game", seconds: 600 }],
    commands: [],
    liveRefreshUrl: `/f/${family.id}/devices/${device.id}/live`,
  });

  // Present on Overview
  assert.match(html, /id="device-live-summary"/);
  assert.match(html, /data-refresh-url="\/f\/fam-1\/devices\/dev-1\/live"/);
  assert.match(html, /id="manual-sync-heading"/);
  assert.match(html, /action="\/f\/fam-1\/devices\/dev-1\/sync"/);

  // Moved off Overview to Controls & Safety and Device & Danger Zone
  assert.doesNotMatch(html, /id="pause_minutes"/);
  assert.doesNotMatch(html, /id="device-live-commands"/);
  assert.doesNotMatch(html, /id="device-restore-code"/);
  assert.doesNotMatch(html, /id="device-recovery-code"/);
  assert.doesNotMatch(html, /id="danger-zone"/);
  assert.doesNotMatch(html, /action="\/f\/fam-1\/devices\/dev-1\/commands"/);
  assert.doesNotMatch(html, /action="\/f\/fam-1\/devices\/dev-1\/capture"/);
});

test("Controls & Safety owns limits summary, quick commands, location, asks, and live commands", () => {
  const html = deviceControlsPage({
    ...base,
    commands: [{ id: "c1", kind: "pause", state: "queued", issued_at: "2026-12-06T17:50:00Z" }],
    timeRequests: [{ id: "r1", package_name: "com.example.game", minutes_requested: 15, note: "Homework" }],
    location: { available: true, latitude: 39.5, longitude: -119.8, observed_at: "2026-12-06T17:50:00Z" },
    liveRefreshUrl: `/f/${family.id}/devices/${device.id}/live`,
  });

  // Active tab + sub-nav links to Limits, Advanced, Calendar, Updates
  assert.match(html, /href="\/f\/fam-1\/devices\/dev-1\/controls" aria-current="page">Controls &amp; Safety<\/a>/);
  assert.match(html, /href="\/f\/fam-1\/devices\/dev-1\/policy"/);
  assert.match(html, /href="\/f\/fam-1\/devices\/dev-1\/policy\/advanced"/);
  assert.match(html, /href="\/f\/fam-1\/devices\/dev-1\/calendar"/);
  assert.match(html, /href="\/f\/fam-1\/devices\/dev-1\/updates"/);

  // Quick controls, asks, location, and live commands target
  assert.match(html, /id="pause_minutes"/);
  assert.match(html, /name="kind" value="resume"/);
  assert.match(html, /name="kind" value="lost_mode"/);
  assert.match(html, /name="kind" value="bonus_time"/);
  assert.match(html, /name="kind" value="override_allow"/);
  assert.match(html, /name="kind" value="check_update"/);
  assert.match(html, /name="return_to" value="\/f\/fam-1\/devices\/dev-1\/controls"/);
  assert.match(html, /id="device-live-commands"[^>]*data-refresh-url="\/f\/fam-1\/devices\/dev-1\/live"/);
});

test("Device & Danger Zone owns management links, capture, codes, sneakernet, and Danger Zone", () => {
  const html = deviceSettingsPage({
    ...base,
    commands: [],
    capture: { retention_days: 30, blocked: [] },
    installedApps: [{ package: "com.example.game", label: "Game" }],
    breakglass: { registered: true, created_at: "2026-12-06T17:00:00Z", digits: 8, period_seconds: 30 },
  });

  assert.match(html, /href="\/f\/fam-1\/devices\/dev-1\/settings" aria-current="page">Device &amp; Danger Zone<\/a>/);
  assert.match(html, /href="\/f\/fam-1\/devices\/dev-1\/owner"/);
  assert.match(html, /href="\/f\/fam-1\/devices\/dev-1\/managed"/);
  assert.match(html, /action="\/f\/fam-1\/devices\/dev-1\/capture"/);
  assert.match(html, /action="\/f\/fam-1\/devices\/dev-1\/restore-code"/);
  assert.match(html, /action="\/f\/fam-1\/devices\/dev-1\/recovery-code"/);
  assert.match(html, /action="\/f\/fam-1\/devices\/dev-1\/breakglass"/);
  assert.match(html, /action="\/f\/fam-1\/devices\/dev-1\/sneakernet\/policy"/);
  assert.match(html, /id="danger-zone"/);
});

test("previously orphaned device routes render consistent deviceNavigation", () => {
  const files = filesPage({ family, device, entries: [], prefix: "", limit: 100, offset: 0 });
  assert.match(files, /href="\/f\/fam-1\/devices\/dev-1\/diary" aria-current="page">Activity &amp; Diary<\/a>/);
  assert.match(files, /href="\/f\/fam-1\/devices\/dev-1\/files" aria-current="page">Files<\/a>/);

  const updates = updatesPage({
    family,
    device,
    csrf: "csrf-token",
    gate: null,
    repository: null,
    candidate: null,
    policyBody: { rules: {} },
  });
  assert.match(updates, /href="\/f\/fam-1\/devices\/dev-1\/controls" aria-current="page">Controls &amp; Safety<\/a>/);
  assert.match(updates, /href="\/f\/fam-1\/devices\/dev-1\/updates" aria-current="page">Updates<\/a>/);

  const managed = managedPhonePage({ device, family, isOwner: true });
  assert.match(managed, /href="\/f\/fam-1\/devices\/dev-1\/settings" aria-current="page">Device &amp; Danger Zone<\/a>/);
  assert.match(managed, /href="\/f\/fam-1\/devices\/dev-1\/managed" aria-current="page"/);

  const owner = deviceOwnerPage({
    device,
    family,
    email: "parent@example.com",
    managed: true,
    policy: { current_revision: 1 },
    revision: null,
  });
  assert.match(owner, /href="\/f\/fam-1\/devices\/dev-1\/settings" aria-current="page">Device &amp; Danger Zone<\/a>/);
  assert.match(owner, /href="\/f\/fam-1\/devices\/dev-1\/owner" aria-current="page"/);
});

test("POST handlers redirect back to their owning sub-pages", () => {
  const commands = routeSource("/f/:familyId/devices/:deviceId/commands", "post");
  assert.match(commands, /controlsBack = `\$\{devicePath\}\/controls`/);
  assert.match(commands, /settingsBack = `\$\{devicePath\}\/settings`/);
  assert.match(commands, /isSettingsCommand = kind === "reset_device" \|\| kind === "unenroll_device_owner"/);

  const capture = routeSource("/f/:familyId/devices/:deviceId/capture", "post");
  assert.match(capture, /\/devices\/\$\{deviceId\}\/settings/);

  const sneakernet = routeSource("/f/:familyId/devices/:deviceId/sneakernet/policy", "post");
  assert.match(sneakernet, /\/devices\/\$\{deviceId\}\/settings/);

  const remove = routeSource("/f/:familyId/devices/:deviceId/remove", "post");
  assert.match(remove, /\/devices\/\$\{deviceId\}\/settings\?error=/);
});
