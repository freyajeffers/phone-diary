import assert from "node:assert/strict";
import test from "node:test";

import { advancedPolicyPage, devicePage, policyPage } from "../src/views.js";
import {
  editorRequiredCategories,
  managedDevicePolicyDefaults,
  managedDevicePolicyFromEditorFields,
  policyEditorDefaults,
  policyFromEditorFields,
} from "../src/lib/policy-editor.js";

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

test("managed-device defaults keep the policy block additive", () => {
  const body = {
    rules: { apps: [{ package: "com.example", daily_budget_seconds: 60 }] },
    device_owner: {
      hardening_profile: "strict",
      hidden_system_apps: ["ignored-by-unknown-shape"],
      system_apps: { restore: false, hidden: ["com.example.bloat"] },
      focus_lock_task: { enabled: true, packages: ["com.example.study"], schedule: { start: "08:30", end: "10:15" } },
      bedtime: { start: "22:00", end: "07:00" },
      always_on_vpn: { package: "com.example.vpn", lockdown: true, allowlist: ["com.example.sync"] },
      frp_account_ids: ["parent@example.test"],
    },
  };
  const defaults = managedDevicePolicyDefaults(body);
  assert.equal(defaults.enabled, true);
  assert.equal(defaults.hardening_profile, "strict");
  assert.deepEqual(defaults.hidden_system_apps, ["com.example.bloat"]);
  assert.deepEqual(defaults.focus_packages, ["com.example.study"]);

  const form = new URLSearchParams();
  form.set("managed_device_owner", "on");
  form.set("device_owner_hardening_profile", "standard");
  form.set("device_owner_enforcement_mode", "suspend");
  form.set("device_owner_private_dns_host", "family.example.test");
  form.set("device_owner_vpn_package", "com.example.vpn");
  form.set("device_owner_update_repository_url", "https://fdroid.freyajeffers.rocks/repo/");
  form.set("device_owner_curated_update_packages", "com.jeffers.pantrycraft");
  form.set("device_owner_allowed_system_apps", "com.android.camera\ncom.android.dialer");
  form.set("device_owner_hidden_system_apps", "com.example.bloat\ncom.example.store");
  form.set("device_owner_focus_packages", "com.example.study\ncom.android.dialer");
  form.set("device_owner_vpn_allowlist", "com.example.sync");
  form.set("device_owner_frp_accounts", "parent@example.test\nparent@example.test");
  form.set("device_owner_auto_update", "on");
  form.set("device_owner_restore_system_apps", "on");
  form.set("device_owner_focus_enabled", "on");
  form.set("device_owner_focus_start", "08:30");
  form.set("device_owner_focus_end", "10:15");
  form.set("device_owner_bedtime_start", "22:00");
  form.set("device_owner_bedtime_end", "07:00");
  form.set("device_owner_lock_debugging", "on");
  form.set("device_owner_lock_factory_reset", "on");
  form.set("device_owner_lock_tethering", "on");
  form.set("device_owner_vpn_lockdown", "on");

  const updated = managedDevicePolicyFromEditorFields(body, form);
  assert.deepEqual(updated.device_owner, {
    auto_update: {
      enabled: true,
      repo_url: "https://fdroid.freyajeffers.rocks/repo/",
      curated_pkgs: ["com.jeffers.pantrycraft"],
    },
    hardening_profile: "standard",
    lock_debugging: true,
    lock_factory_reset: true,
    lock_tethering: true,
    enforcement_mode: "suspend",
    system_apps: {
      restore: true,
      allow: ["com.android.camera", "com.android.dialer"],
      hidden: ["com.example.bloat", "com.example.store"],
    },
    focus_lock_task: { enabled: true, packages: ["com.example.study", "com.android.dialer"], schedule: { start: "08:30", end: "10:15" } },
    bedtime: { start: "22:00", end: "07:00" },
    private_dns_host: "family.example.test",
    always_on_vpn: { package: "com.example.vpn", lockdown: true, allowlist: ["com.example.sync"] },
    frp_account_ids: ["parent@example.test"],
  });
  assert.deepEqual(updated.rules.apps, body.rules.apps);
});

test("partial managed-device edits preserve updater and system-app policy fields", () => {
  const body = {
    device_owner: {
      auto_update: {
        enabled: true,
        repo_url: "https://fdroid.freyajeffers.rocks/repo/",
        curated_pkgs: ["com.jeffers.pantrycraft"],
      },
      system_apps: { restore: true, allow: ["com.android.camera"] },
    },
  };
  const form = new URLSearchParams([
    ["managed_device_owner", "on"],
    ["device_owner_hardening_profile", "strict"],
    ["device_owner_enforcement_mode", "hybrid"],
  ]);

  const updated = managedDevicePolicyFromEditorFields(body, form);

  assert.deepEqual(updated.device_owner.auto_update, body.device_owner.auto_update);
  assert.deepEqual(updated.device_owner.system_apps, body.device_owner.system_apps);
});
test("managed-device defaults read the roadmap aliases without changing signed data", () => {
  const defaults = managedDevicePolicyDefaults({
    device_owner: {
      auto_update: { enabled: false, repo_url: "https://fdroid.freyajeffers.rocks/repo/", curated_pkgs: ["com.jeffers.pantrycraft"] },
      enforcement_mode: "hybrid",
      system_apps: { allow: ["com.android.camera"], hide: ["com.example.bloat"] },
      focus_lock_task: { enabled: true, allow_packages: ["com.example.study"] },
      always_on_vpn: { package: "com.example.vpn", lockdown: true, exempt: ["com.example.sync"] },
    },
  });
  assert.equal(defaults.auto_update, false);
  assert.equal(defaults.update_repository_url, "https://fdroid.freyajeffers.rocks/repo/");
  assert.deepEqual(defaults.curated_update_packages, ["com.jeffers.pantrycraft"]);
  assert.equal(defaults.enforcement_mode, "hybrid");
  assert.deepEqual(defaults.allowed_system_apps, ["com.android.camera"]);
  assert.deepEqual(defaults.hidden_system_apps, ["com.example.bloat"]);
  assert.deepEqual(defaults.focus_packages, ["com.example.study"]);
  assert.deepEqual(defaults.vpn_allowlist, ["com.example.sync"]);
});

test("managed-device editor preserves hybrid enforcement as an explicit choice", () => {
  const form = new URLSearchParams([
    ["managed_device_owner", "on"],
    ["device_owner_enforcement_mode", "hybrid"],
  ]);
  const updated = managedDevicePolicyFromEditorFields({ rules: { apps: [] } }, form);
  assert.equal(updated.device_owner.enforcement_mode, "hybrid");
});

test("unchecked managed-device controls remove only the managed block", () => {
  const body = { rules: { apps: [{ package: "com.example", daily_budget_seconds: 60 }] }, device_owner: { hardening_profile: "strict" } };
  const form = new URLSearchParams();
  form.set("managed_device_owner", "");
  const updated = managedDevicePolicyFromEditorFields(body, form);
  assert.equal("device_owner" in updated, false);
  assert.deepEqual(updated.rules.apps, body.rules.apps);
});

test("managed-device controls are visible without exposing the JSON field vocabulary in checkbox values", () => {
  const html = advancedPolicyPage({
    device,
    policy: { current_revision: 1 },
    revision: revision({ device_owner: { hardening_profile: "strict", focus_lock_task: { enabled: true } } }),
    family,
    email: "parent@example.com",
    csrf: "csrf",
  });
  assert.match(html, /Managed device controls/);
  assert.match(html, /Strict/);
  assert.match(html, /Private DNS/);
  assert.match(html, /Always-on VPN/);
  assert.match(html, /Factory-reset protection/);
  assert.match(html, /name="device_owner_lock_tethering"/);
  assert.match(html, /name="managed_device_owner"/);
  assert.doesNotMatch(html, /name="device_owner_hardening_profile" value="device_owner/);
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
