// @ts-check
// The Phase 12 editor fields: browsers, wireless guardrails and the Android update policy.
//
// These are the three blocks a Device Owner can only express through a dedicated platform
// call, so the document is the whole contract: what the form writes, what the page renders
// beside it, and what a phone that has never heard of the field does (nothing).

import assert from "node:assert/strict";
import { test } from "node:test";

import {
  managedDevicePolicyDefaults,
  managedDevicePolicyFromEditorFields,
  managedGuardrailBlocks,
} from "../src/lib/policy-editor.js";
import { deviceOwnerFieldsHtml, safetyAndNewAppsFieldsHtml } from "../src/views/policy-forms.js";

/** A managed form as the advanced page posts it: every Device Owner field is present. */
/** @param {Record<string, string>} [body] */
function managedForm(body = {}) {
  const form = new URLSearchParams({
    managed_device_owner: "on",
    device_owner_hardening_profile: "standard",
    device_owner_enforcement_mode: "overlay",
    device_owner_wifi_security: "open",
    device_owner_os_update_mode: "automatic",
    device_owner_os_update_stale_days: "14",
    ...body,
  });
  return form;
}

function ownerOf(body) {
  return managedDevicePolicyFromEditorFields({}, managedForm(body)).device_owner;
}

test("a browser policy is written only when the switch is on", () => {
  const withBrowser = ownerOf({
    device_owner_browser_enabled: "on",
    device_owner_browser_packages: "com.android.chrome\ncom.brave.browser",
    device_owner_browser_safe_search: "on",
  });
  assert.deepEqual(withBrowser.browser_policy, {
    enabled: true,
    packages: ["com.android.chrome", "com.brave.browser"],
    safe_search: true,
    youtube_restricted: false,
  });

  const withoutBrowser = ownerOf({});
  assert.equal("browser_policy" in withoutBrowser, false, "an unticked switch removes the block");
});

test("an empty package list leaves the three default browsers to the phone", () => {
  const owner = ownerOf({ device_owner_browser_enabled: "on" });
  assert.equal("packages" in owner.browser_policy, false);
});

test("wireless guardrails are absent until one of them is set", () => {
  assert.equal("network_guardrails" in ownerOf({}), false);

  const owner = ownerOf({
    device_owner_wifi_security: "personal",
    device_owner_wifi_ssids: "Home Wi-Fi\nSchool",
    device_owner_lock_airplane_mode: "on",
    device_owner_lock_mobile_network_config: "on",
  });
  assert.deepEqual(owner.network_guardrails, {
    min_wifi_security: "personal",
    wifi_ssid_allowlist: ["Home Wi-Fi", "School"],
    lock_wifi_config: false,
    lock_airplane_mode: true,
    lock_data_roaming: false,
    lock_mobile_network_config: true,
    lock_location_config: false,
  });
});

test("an unknown Wi-Fi floor falls back to no floor rather than to a wrong one", () => {
  const owner = ownerOf({ device_owner_wifi_security: "wep", device_owner_lock_data_roaming: "on" });
  assert.equal(owner.network_guardrails.min_wifi_security, "open");
});

test("the update policy is absent on automatic and keeps its window on windowed", () => {
  assert.equal("os_update" in ownerOf({ device_owner_os_update_mode: "automatic" }), false);

  const windowed = ownerOf({
    device_owner_os_update_mode: "windowed",
    device_owner_os_update_start: "02:00",
    device_owner_os_update_end: "04:00",
    device_owner_os_update_stale_days: "21",
  });
  assert.deepEqual(windowed.os_update, {
    mode: "windowed",
    window: { start: "02:00", end: "04:00" },
    stale_after_days: 21,
  });

  const frozen = ownerOf({ device_owner_os_update_mode: "freeze" });
  assert.equal(frozen.os_update.mode, "freeze");
  assert.equal("window" in frozen.os_update, false);
});

test("a form from before these fields existed leaves the stored blocks alone", () => {
  const existing = {
    browser_policy: { enabled: true, packages: ["com.android.chrome"] },
    network_guardrails: { min_wifi_security: "personal" },
    os_update: { mode: "freeze" },
  };
  const form = new URLSearchParams({ managed_device_owner: "on" });
  assert.deepEqual(managedGuardrailBlocks(form, existing), existing);

  // …and the POST keeps them, rather than publishing a policy that silently dropped them.
  const owner = managedDevicePolicyFromEditorFields({ device_owner: existing }, form).device_owner;
  assert.deepEqual(owner.browser_policy, existing.browser_policy);
  assert.deepEqual(owner.network_guardrails, existing.network_guardrails);
  assert.deepEqual(owner.os_update, existing.os_update);
});

test("the stored blocks are read back into the editor's fields", () => {
  const managed = managedDevicePolicyDefaults({
    device_owner: {
      browser_policy: { enabled: true, packages: ["com.brave.browser"], safe_search: false },
      network_guardrails: {
        min_wifi_security: "enterprise",
        wifi_ssid_allowlist: ["District Wi-Fi"],
        lock_wifi_config: true,
        lock_location_config: true,
      },
      os_update: { mode: "windowed", window: { start: "02:30", end: "04:30" }, stale_after_days: 30 },
    },
  });

  assert.equal(managed.browser_enabled, true);
  assert.deepEqual(managed.browser_packages, ["com.brave.browser"]);
  assert.equal(managed.browser_safe_search, false);
  assert.equal(managed.browser_youtube_restricted, true, "an absent switch keeps the safe default");
  assert.equal(managed.wifi_security, "enterprise");
  assert.deepEqual(managed.wifi_ssids, ["District Wi-Fi"]);
  assert.equal(managed.lock_wifi_config, true);
  assert.equal(managed.lock_location_config, true);
  assert.equal(managed.lock_airplane_mode, false);
  assert.equal(managed.os_update_mode, "windowed");
  assert.equal(managed.os_update_start, "02:30");
  assert.equal(managed.os_update_end, "04:30");
  assert.equal(managed.os_update_stale_days, 30);
});

test("the legacy ssids key is shown as the allowlist", () => {
  const managed = managedDevicePolicyDefaults({ device_owner: { network_guardrails: { ssids: ["Home"] } } });
  assert.deepEqual(managed.wifi_ssids, ["Home"]);
});

test("a document with no managed block shows the editor's defaults", () => {
  const managed = managedDevicePolicyDefaults({});
  assert.equal(managed.browser_enabled, false);
  assert.equal(managed.wifi_security, "open");
  assert.equal(managed.os_update_mode, "automatic");
  assert.equal(managed.os_update_stale_days, 14);
  assert.deepEqual(managed.wifi_ssids, []);
});

test("the page renders every guardrail field the route reads", () => {
  const html = deviceOwnerFieldsHtml({}, { info: { device_owner: "true" } }, { id: "f1" });
  for (const name of [
    "device_owner_browser_enabled",
    "device_owner_browser_packages",
    "device_owner_browser_safe_search",
    "device_owner_browser_youtube_restricted",
    "device_owner_wifi_security",
    "device_owner_wifi_ssids",
    "device_owner_lock_wifi_config",
    "device_owner_lock_airplane_mode",
    "device_owner_lock_data_roaming",
    "device_owner_lock_mobile_network_config",
    "device_owner_lock_location_config",
    "device_owner_os_update_mode",
    "device_owner_os_update_start",
    "device_owner_os_update_end",
    "device_owner_os_update_stale_days",
  ]) {
    assert.match(html, new RegExp(`name="${name}"`), `${name} is missing from the form`);
  }
  assert.match(html, /starts and ends on the half hour/, "the window's own rule is on the page");
  const safetyHtml = safetyAndNewAppsFieldsHtml({});
  assert.match(safetyHtml, /placeholder="Parent, 555-0100"/);
  assert.doesNotMatch(safetyHtml, /\bMum\b/);
  assert.doesNotMatch(html, /\bMum\b/);
});
