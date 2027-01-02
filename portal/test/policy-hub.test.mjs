import assert from "node:assert/strict";
import test from "node:test";

import { formErrorTarget } from "../src/lib/csrf.js";
import {
  FOCUS_WINDOW,
  POLICY_TABS,
  managedDevicePolicyFromEditorFields,
  normalizePolicyTab,
  readDailyWindow,
  withApprovedPackage,
} from "../src/lib/policy-editor.js";
import { advancedPolicyPage, policyPage } from "../src/views.js";
import { deviceNavigation } from "../src/views/frame.js";

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Robin's phone", info: { device_owner: "true" } };
const baseBody = {
  rules: {
    apps: [
      { package: "com.example.game", daily_budget_seconds: 2700 },
      { package: "com.example.video", daily_budget_seconds: 1800 },
    ],
    capture: { sync_minutes: 15, location_minutes: 15, location_providers: ["fused"] },
    collection: { required: ["app_usage", "notifications"] },
    exceptions: [{ kind: "emergency_calling" }],
  },
  device_owner: {
    hardening_profile: "standard",
    lock_tethering: true,
    bedtime: { start: "21:00", end: "07:00" },
    camera: { disabled_during_bedtime: true },
    focus_lock_task: { enabled: true, packages: ["com.example.study"], schedule: { start: "16:00", end: "18:00" } },
    quarantine: { enabled: true, approved: ["com.example.reader"] },
    ice_contact: "Parent, 555-0100",
    browser_policy: { enabled: true, packages: ["com.android.chrome"], safe_search: true, youtube_restricted: true },
  },
};
const revision = { revision: 4, body: baseBody };
const policy = { current_revision: 4 };
const installedApps = [
  { package: "com.example.game", label: "Game" },
  { package: "com.example.video", label: "Video" },
  { package: "com.example.newapp", label: "New App", quarantined: true },
];
const shared = {
  device,
  policy,
  revision,
  family,
  email: "parent@example.com",
  csrf: "csrf-token",
  installedApps,
};

test("normalizePolicyTab maps canonical and legacy tab/section names", () => {
  assert.deepEqual(POLICY_TABS, ["apps", "schedules", "safety", "collection"]);
  assert.equal(normalizePolicyTab(""), "apps");
  assert.equal(normalizePolicyTab(undefined), "apps");
  assert.equal(normalizePolicyTab("limits"), "apps");
  assert.equal(normalizePolicyTab("apps"), "apps");
  assert.equal(normalizePolicyTab("schedules"), "schedules");
  assert.equal(normalizePolicyTab("safety"), "safety");
  assert.equal(normalizePolicyTab("collection"), "collection");
  assert.equal(normalizePolicyTab("advanced"), "collection");
  assert.equal(normalizePolicyTab("unknown-value"), "apps");
});

test("deviceNavigation exposes a single Policy link and normalizes legacy limits/advanced keys", () => {
  const nav = deviceNavigation(family, device, "policy");
  assert.match(nav, />Policy<\/a>/);
  assert.doesNotMatch(nav, />Limits<\/a>/);
  assert.doesNotMatch(nav, />Advanced collection<\/a>/);
  assert.match(nav, /href="\/f\/family-1\/devices\/device-1\/policy" aria-current="page">Policy<\/a>/);
  assert.match(deviceNavigation(family, device, "limits"), /href="\/f\/family-1\/devices\/device-1\/policy" aria-current="page">Policy<\/a>/);
  assert.match(deviceNavigation(family, device, "advanced"), /href="\/f\/family-1\/devices\/device-1\/policy" aria-current="page">Policy<\/a>/);
});

test("all four Policy Hub tabs render the shared header, summary strip, server-rendered tab bar, and zero inline JS", () => {
  const expectedCurrent = {
    apps: `/f/${family.id}/devices/${device.id}/policy`,
    schedules: `/f/${family.id}/devices/${device.id}/policy?tab=schedules`,
    safety: `/f/${family.id}/devices/${device.id}/policy?tab=safety`,
    collection: `/f/${family.id}/devices/${device.id}/policy?tab=collection`,
  };

  for (const tab of POLICY_TABS) {
    const html = policyPage({ ...shared, tab });
    assert.match(html, /<h1>Policy · Robin&#39;s phone<\/h1>/);
    // Active policy summary strip has all four items.
    assert.match(html, /<dl class="policy-summary" aria-label="Active policy summary">/);
    assert.match(html, /<dt>App budgets:<\/dt><dd>2 limited<\/dd>/);
    assert.match(html, /<dt>Bedtime:<\/dt><dd>21:00–07:00<\/dd>/);
    assert.match(html, /<dt>Focus:<\/dt><dd>16:00–18:00<\/dd>/);
    assert.match(html, /<dt>Safety:<\/dt><dd>New apps held<\/dd>/);

    // Server-rendered tab bar marks exactly the active tab with aria-current="page".
    const nav = html.match(/<nav class="policy-tabs" aria-label="Policy sections">([\s\S]*?)<\/nav>/)?.[1] ?? "";
    const links = [...nav.matchAll(/<a href="([^"]+)"([^>]*)>/g)];
    assert.equal(links.length, 4, `${tab}: tab bar should have 4 links`);
    const active = links.filter(([, , attrs]) => attrs.includes('aria-current="page"'));
    assert.equal(active.length, 1, `${tab}: exactly one tab should be marked current`);
    assert.equal(active[0][1], expectedCurrent[tab], `${tab}: active link href should match`);

    // Zero inline JS or event handlers.
    assert.doesNotMatch(html, /<script\b/i, `${tab}: must not include inline script`);
    assert.doesNotMatch(html, /\son[a-z]+\s*=/i, `${tab}: must not include inline event handlers`);

    // Hidden section input matches the active tab.
    assert.match(html, new RegExp(`<input type="hidden" name="section" value="${tab}">`));
  }
});

test("Schedules tab renders Bedtime and Focus time side-by-side cards with visual bedtime bar and emergency note", () => {
  const html = policyPage({ ...shared, tab: "schedules" });
  assert.match(html, /<div class="policy-cards">/);
  assert.match(html, /<h2 id="bedtime-heading">Bedtime<\/h2>/);
  assert.match(html, /<div class="bedtime-bar" aria-hidden="true">/);
  assert.match(html, /<h2 id="focus-heading">Focus time<\/h2>/);
  assert.match(html, /name="device_owner_focus_enabled"[^>]*checked/);
  assert.match(html, /name="device_owner_focus_start" type="time" value="16:00"/);
  assert.match(html, /name="device_owner_focus_end" type="time" value="18:00"/);
  assert.match(html, /Phone dialer and emergency calls always stay available\./);
  assert.match(html, /Publish schedules/);
});

test("Safety rules tab renders quarantine, pending approvals with Approve button, browser safety, and ICE contact", () => {
  const html = policyPage({ ...shared, tab: "safety" });
  assert.match(html, /<h2 id="safety-new-apps-heading">New apps<\/h2>/);
  assert.match(html, /name="device_owner_quarantine_enabled"[^>]*checked/);
  assert.match(html, /Waiting for approval \(1\)/);
  assert.match(html, /<button type="submit" name="approve" value="com\.example\.newapp" class="link">Approve<\/button>/);
  assert.match(html, /name="device_owner_browser_enabled"[^>]*checked/);
  assert.match(html, /name="device_owner_browser_safe_search"[^>]*checked/);
  assert.match(html, /name="device_owner_browser_youtube_restricted"[^>]*checked/);
  assert.match(html, /name="device_owner_ice_contact"[^>]*value="Parent, 555-0100"/);
  assert.match(html, /Publish safety rules/);
});

test("advancedPolicyPage renders the Data & device tab with collection, hardening, and raw JSON", () => {
  const html = advancedPolicyPage({ ...shared });
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/policy\?tab=collection" aria-current="page">Data &amp; device<\/a>/);
  assert.match(html, /<input type="hidden" name="section" value="collection">/);
  assert.match(html, /Managed device controls/);
  assert.match(html, /name="raw_body"/);
  // Everyday controls are on Schedules and Safety rules, not duplicated in Data & device.
  assert.doesNotMatch(html, /name="device_owner_bedtime_start"/);
  assert.doesNotMatch(html, /name="device_owner_focus_enabled"/);
  assert.doesNotMatch(html, /name="device_owner_quarantine_enabled"/);
  assert.doesNotMatch(html, /name="device_owner_browser_enabled"/);
});

test("scoped managedDevicePolicyFromEditorFields preserves fields belonging to other tabs", () => {
  // 1. Editing Schedules preserves Safety rules and Data & device hardening.
  const schedulesForm = new URLSearchParams({
    section: "schedules",
    device_owner_bedtime_start: "20:30",
    device_owner_bedtime_end: "06:30",
    device_owner_focus_enabled: "on",
    device_owner_focus_start: "15:00",
    device_owner_focus_end: "17:00",
    device_owner_focus_packages: "com.example.math",
  });
  const afterSchedules = managedDevicePolicyFromEditorFields(baseBody, schedulesForm, { section: "schedules" });
  assert.deepEqual(afterSchedules.device_owner.bedtime, { start: "20:30", end: "06:30" });
  assert.equal(afterSchedules.device_owner.camera, undefined);
  assert.deepEqual(afterSchedules.device_owner.focus_lock_task, {
    enabled: true,
    packages: ["com.example.math"],
    schedule: { start: "15:00", end: "17:00" },
  });
  // Other tabs untouched:
  assert.deepEqual(afterSchedules.device_owner.quarantine, baseBody.device_owner.quarantine);
  assert.equal(afterSchedules.device_owner.ice_contact, baseBody.device_owner.ice_contact);
  assert.deepEqual(afterSchedules.device_owner.browser_policy, baseBody.device_owner.browser_policy);
  assert.equal(afterSchedules.device_owner.hardening_profile, "standard");
  assert.equal(afterSchedules.device_owner.lock_tethering, true);

  // 2. Editing Safety rules (plus quick Approve via withApprovedPackage) preserves Schedules and Hardening.
  const safetyForm = new URLSearchParams({
    section: "safety",
    device_owner_quarantine_enabled: "on",
    device_owner_quarantine_approved: "com.example.reader",
    device_owner_ice_contact: "Mom, 555-0199",
    device_owner_browser_enabled: "on",
    device_owner_browser_safe_search: "on",
    device_owner_browser_packages: "com.android.chrome",
  });
  const approvedResult = withApprovedPackage(
    managedDevicePolicyFromEditorFields(baseBody, safetyForm, { section: "safety" }),
    "com.example.newapp",
  );
  assert.equal(approvedResult.ok, true);
  const afterSafety = approvedResult.body;
  assert.deepEqual(afterSafety.device_owner.quarantine, {
    enabled: true,
    approved: ["com.example.reader", "com.example.newapp"],
  });
  assert.equal(afterSafety.device_owner.ice_contact, "Mom, 555-0199");
  assert.equal(afterSafety.device_owner.browser_policy.youtube_restricted, false);
  // Other tabs untouched:
  assert.deepEqual(afterSafety.device_owner.bedtime, baseBody.device_owner.bedtime);
  assert.deepEqual(afterSafety.device_owner.focus_lock_task, baseBody.device_owner.focus_lock_task);
  assert.equal(afterSafety.device_owner.lock_tethering, true);

  // 3. Editing Data & device hardening preserves Schedules and Safety rules.
  const collectionForm = new URLSearchParams({
    section: "collection",
    managed_device_owner: "on",
    device_owner_hardening_profile: "strict",
  });
  const afterCollection = managedDevicePolicyFromEditorFields(baseBody, collectionForm, { section: "collection" });
  assert.equal(afterCollection.device_owner.hardening_profile, "strict");
  assert.equal(afterCollection.device_owner.lock_tethering, false);
  // Schedules and Safety untouched:
  assert.deepEqual(afterCollection.device_owner.bedtime, baseBody.device_owner.bedtime);
  assert.deepEqual(afterCollection.device_owner.focus_lock_task, baseBody.device_owner.focus_lock_task);
  assert.deepEqual(afterCollection.device_owner.quarantine, baseBody.device_owner.quarantine);
  assert.equal(afterCollection.device_owner.ice_contact, baseBody.device_owner.ice_contact);
  assert.deepEqual(afterCollection.device_owner.browser_policy, baseBody.device_owner.browser_policy);
});

test("focus time window validation catches half-filled or identical times", () => {
  const same = readDailyWindow(
    new URLSearchParams({ device_owner_focus_start: "16:00", device_owner_focus_end: "16:00" }),
    FOCUS_WINDOW,
  );
  assert.equal(same.problems.length, 1);
  assert.equal(same.problems[0].field, "device_owner_focus_end");

  const half = readDailyWindow(
    new URLSearchParams({ device_owner_focus_start: "16:00", device_owner_focus_end: "" }),
    FOCUS_WINDOW,
  );
  assert.equal(half.problems.length, 1);
  assert.equal(half.problems[0].field, "device_owner_focus_end");
});

test("CSRF failure redirects back to the active Policy Hub tab", () => {
  const path = "/f/family-1/devices/device-1/policy";
  const fieldFor = (map) => (name) => map[name] ?? "";
  assert.equal(formErrorTarget({ path, field: fieldFor({ section: "apps" }) })?.path, path);
  assert.equal(formErrorTarget({ path, field: fieldFor({ section: "schedules" }) })?.path, `${path}?tab=schedules`);
  assert.equal(formErrorTarget({ path, field: fieldFor({ section: "safety" }) })?.path, `${path}?tab=safety`);
  assert.equal(formErrorTarget({ path, field: fieldFor({ section: "collection" }) })?.path, `${path}?tab=collection`);
  assert.equal(formErrorTarget({ path, field: fieldFor({ section: "advanced" }) })?.path, `${path}/advanced`);
});
