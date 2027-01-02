// @ts-check
// The Phase 12 editor fields: browsers, wireless guardrails and the Android update policy.
//
// These are the three blocks a Device Owner can only express through a dedicated platform
// call, so the document is the whole contract: what the form writes, what the page renders
// beside it, and what a phone that has never heard of the field does (nothing).

import assert from "node:assert/strict";
import { test } from "node:test";

import {
  MAX_BROWSER_DOMAIN_ENTRIES,
  PRIVATE_DNS_PRESETS,
  managedDevicePolicyDefaults,
  managedDevicePolicyFromEditorFields,
  managedGuardrailBlocks,
  privateDnsPresetForHost,
  readBrowserDomainList,
  restoreWebDefaults,
} from "../src/lib/policy-editor.js";
import { advancedPolicyPage } from "../src/views/pages-policy.js";
import { deviceOwnerFieldsHtml } from "../src/views/policy-forms.js";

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
    "device_owner_private_dns_preset",
    "device_owner_private_dns_host",
    "device_owner_browser_enabled",
    "device_owner_browser_packages",
    "device_owner_browser_safe_search",
    "device_owner_browser_youtube_restricted",
    "device_owner_browser_url_allowlist",
    "device_owner_browser_url_blocklist",
    "web_defaults_action",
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
  assert.match(html, /com\.android\.chrome, com\.brave\.browser, com\.microsoft\.emmx/, "Chromium-only scope is stated");
  assert.match(html, /Firefox or in-app WebViews/, "non-Chromium limitation is stated");
  assert.match(html, /placeholder="Parent, 555-0100"/);
  assert.doesNotMatch(html, /\bMum\b/);
});

test("browser domain allowlist and blocklist normalize, serialize, and read back", () => {
  const owner = ownerOf({
    device_owner_browser_enabled: "on",
    device_owner_browser_safe_search: "on",
    device_owner_browser_youtube_restricted: "on",
    device_owner_browser_url_allowlist: "  KhanAcademy.org \n sub.school.edu., khanacademy.org ",
    device_owner_browser_url_blocklist: "*\nVideo.Example.COM",
  });
  assert.deepEqual(owner.browser_policy.url_allowlist, ["khanacademy.org", "sub.school.edu"]);
  assert.deepEqual(owner.browser_policy.url_blocklist, ["*", "video.example.com"]);

  const defaults = managedDevicePolicyDefaults({ device_owner: owner });
  assert.deepEqual(defaults.browser_url_allowlist, ["khanacademy.org", "sub.school.edu"]);
  assert.deepEqual(defaults.browser_url_blocklist, ["*", "video.example.com"]);

  // Clearing the textareas removes the keys cleanly.
  const cleared = ownerOf({
    device_owner_browser_enabled: "on",
    device_owner_browser_url_allowlist: "",
    device_owner_browser_url_blocklist: "",
  });
  assert.equal("url_allowlist" in cleared.browser_policy, false);
  assert.equal("url_blocklist" in cleared.browser_policy, false);
});

test("readBrowserDomainList rejects schemes, paths, IPv4, and lists over 100 entries", () => {
  const withScheme = readBrowserDomainList(
    new URLSearchParams({ device_owner_browser_url_blocklist: "https://video.example.com" }),
    "device_owner_browser_url_blocklist",
    "Blocked websites",
  );
  assert.equal(withScheme.problems.length, 1);
  assert.equal(withScheme.problems[0].field, "device_owner_browser_url_blocklist");
  assert.match(withScheme.problems[0].message, /without schemes/);

  const withPath = readBrowserDomainList(
    new URLSearchParams({ device_owner_browser_url_allowlist: "school.edu/math\n192.168.1.1" }),
    "device_owner_browser_url_allowlist",
    "Allowed websites",
  );
  assert.equal(withPath.problems.length, 1);
  assert.match(withPath.problems[0].message, /invalid domain pattern/);

  const tooManyRaw = Array.from({ length: MAX_BROWSER_DOMAIN_ENTRIES + 1 }, (_, i) => `site${i}.example.com`).join("\n");
  const tooMany = readBrowserDomainList(
    new URLSearchParams({ device_owner_browser_url_blocklist: tooManyRaw }),
    "device_owner_browser_url_blocklist",
    "Blocked websites",
  );
  assert.equal(tooMany.problems.length, 1);
  assert.match(tooMany.problems[0].message, /at most 100 domains/);
  assert.equal(tooMany.entries.length, MAX_BROWSER_DOMAIN_ENTRIES);
});

test("Private DNS preset selector populates curated hostnames and preserves Custom manual entry", () => {
  const familyPreset = PRIVATE_DNS_PRESETS.find((p) => p.id === "family");
  assert.ok(familyPreset?.host);
  assert.equal(privateDnsPresetForHost(""), "automatic");
  assert.equal(privateDnsPresetForHost(familyPreset.host), "family");
  assert.equal(privateDnsPresetForHost("custom.dns.example"), "custom");

  const fromPreset = ownerOf({
    device_owner_private_dns_preset: "family",
    device_owner_private_dns_host: "",
  });
  assert.equal(fromPreset.private_dns_host, familyPreset.host);

  const fromCustom = ownerOf({
    device_owner_private_dns_preset: "custom",
    device_owner_private_dns_host: "dns.example.test",
  });
  assert.equal(fromCustom.private_dns_host, "dns.example.test");

  const fromAutomatic = ownerOf({
    device_owner_private_dns_preset: "automatic",
    device_owner_private_dns_host: familyPreset.host,
  });
  assert.equal(fromAutomatic.private_dns_host, null);

  // Legacy forms without the preset selector still preserve manual entry.
  const legacy = ownerOf({ device_owner_private_dns_host: "dns.example.test" });
  assert.equal(legacy.private_dns_host, "dns.example.test");
});

test("restoreWebDefaults resets domain lists, SafeSearch, YouTube Restricted Mode, and DNS preset without mutating unrelated blocks", () => {
  const before = {
    rules: { apps: [{ package: "com.example.game", daily_budget_seconds: 1800 }] },
    device_owner: {
      hardening_profile: "strict",
      private_dns_host: "family.cloudflare-dns.com",
      browser_policy: {
        enabled: true,
        packages: ["com.android.chrome"],
        safe_search: false,
        youtube_restricted: false,
        url_allowlist: ["school.edu"],
        url_blocklist: ["video.example.com"],
      },
    },
  };
  const restored = restoreWebDefaults(before);
  assert.equal(restored.body.device_owner.private_dns_host, null);
  assert.deepEqual(restored.body.device_owner.browser_policy, {
    enabled: true,
    packages: ["com.android.chrome"],
    safe_search: true,
    youtube_restricted: true,
  });
  assert.equal(restored.body.device_owner.hardening_profile, "strict");
  assert.deepEqual(restored.body.rules, before.rules);
  assert.ok(restored.changes.length >= 4);

  const html = advancedPolicyPage({
    device: { id: "d1", nickname: "Sam's phone", info: { device_owner: "true" } },
    policy: { current_revision: 2 },
    revision: { revision: 2, body: before },
    family: { id: "f1" },
    email: "parent@example.test",
    csrf: "tok",
    draftBody: restored.body,
    webDefaultsPreview: restored,
  });
  assert.match(html, /Nothing has been published yet/);
  assert.match(html, /device_owner\.browser_policy\.url_allowlist/);
});
