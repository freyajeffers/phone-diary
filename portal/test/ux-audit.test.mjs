import assert from "node:assert/strict";
import { test } from "node:test";

import {
  CSS,
  accountPage,
  advancedPolicyPage,
  browserLabel,
  devicePage,
  deviceOwnerPage,
  diaryPage,
  errorPage,
  layout,
  managedPhonePage,
  policyPage,
  reportsPage,
  sessionsPage,
  statsPage,
  unenrollCommandStatus,
} from "../src/views.js";

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Child phone", model: "Pixel" };
const common = { device, family, email: "parent@example.com", csrf: "csrf" };

test("family navigation names the parent's main destinations", () => {
  const html = layout({ title: "Home", familyId: family.id, current: "overview", body: "<h1>Home</h1>" });
  for (const label of ["Home", "Requests", "Reports", "Account"]) assert.match(html, new RegExp(`>${label}</a>`));
  assert.match(html, /aria-label="Family navigation"/);
});

test("signed-in pages without a family still expose Account navigation", () => {
  const html = layout({ title: "Set up", email: "parent@example.com", body: "<h1>Set up</h1>" });
  assert.match(html, /aria-label="Account navigation"/);
  assert.match(html, /href="\/account"[^>]*>Account<\/a>/);
});

test("restore form carries its own CSRF token", () => {
  const html = devicePage({
    ...common,
    policy: { current_revision: 0 },
    revision: null,
    usageRows: [],
    commands: [],
  });
  const form = html.match(/<form method="post" action="\/f\/family-1\/devices\/device-1\/restore-code">[^]*?<\/form>/)?.[0];
  assert.ok(form, "restore form should be rendered");
  assert.match(form, /<input type="hidden" name="csrf" value="csrf">/);
});

test("device pages expose a consistent path to status, policy, diary, and home", () => {
  const html = policyPage({
    ...common,
    policy: { current_revision: 2 },
    revision: { revision: 2, body: { rules: { apps: [] } } },
  });
  for (const label of ["Home", "Device status", "Policy", "Diary", "App budgets", "Schedules", "Safety rules", "Data &amp; device"]) {
    assert.match(html, new RegExp(`>${label}</a>`));
  }
});

test("policy copy distinguishes saving a policy from the phone confirming it", () => {
  const html = policyPage({
    ...common,
    policy: { current_revision: 2 },
    revision: { revision: 2, body: { rules: { apps: [] } } },
  });
  assert.match(html, /Published here first/);
  assert.match(html, /phone confirms it/);
  assert.match(html, /not on the phone yet/);
});

test("advanced collection controls explain consent and group related fields", () => {
  const html = advancedPolicyPage({
    ...common,
    policy: { current_revision: 1 },
    revision: { revision: 1, body: { rules: { collection: { required: [] } } } },
  });
  assert.match(html, /<fieldset/);
  assert.match(html, /<legend>What this policy requires collected<\/legend>/);
  assert.match(html, /A consent choice on the phone is always required/);
  assert.doesNotMatch(html, /value="screen_text"/);
  assert.match(html, /value="collection_6"/);
  assert.match(html, /Screen text \(needs the child(?:&#39;|')s consent\)/);
  assert.doesNotMatch(html, /value="location_precise"/);
  assert.match(html, /value="collection_7"/);
  assert.match(html, /Precise location \(GPS-level; needs the child(?:&#39;|')s consent\)/);
});

test("empty states tell a parent what happened and what to do next", () => {
  const diary = diaryPage({ device, family, entries: [], activity: [] });
  assert.match(diary, /No diary entries yet/);
  assert.match(diary, /check the phone's permissions|collection settings/i);

  const reports = reportsPage({ family, devices: [], totals: new Map(), dates: [], email: "parent@example.com", csrf: "csrf" });
  assert.match(reports, /No phones are connected yet/);
  assert.match(reports, /href="\/f\/family-1"/);
});

test("form controls retain keyboard-friendly grouping and explicit labels", () => {
  const html = advancedPolicyPage({
    ...common,
    policy: { current_revision: 1 },
    revision: { revision: 1, body: { rules: { collection: { required: [] } } } },
  });
  assert.match(html, /<fieldset class="stack">/);
  assert.match(html, /<legend>How often the phone reports<\/legend>/);
  assert.match(html, /for="capture_screen_text"/);
  assert.match(html, /id="capture_screen_text"/);
  assert.match(html, /for="capture_location_minutes"/);
  assert.match(html, /id="capture_location_minutes"/);
  assert.match(html, /role="status"/);
});

test("small screens get a readable, horizontally safe layout", () => {
  assert.match(CSS, /@media \(max-width: 40rem\)/);
  assert.match(CSS, /overflow-x:\s*auto/);
  assert.match(CSS, /header\.bar nav.*width:\s*100%/s);
});

test("the layout gives keyboard users a skip link and a named main landmark", () => {
  const html = layout({ title: "Home", familyId: family.id, body: "<h1>Home</h1>" });
  assert.match(html, /class="skip-link" href="#main-content">Skip to main content<\/a>/);
  assert.match(html, /<main id="main-content">/);
  assert.match(CSS, /\.skip-link/);
});

test("account and session pages keep an obvious account hierarchy", () => {
  const account = accountPage({ email: "parent@example.com", providers: ["google"], passkeys: 0 });
  const sessions = sessionsPage({ csrf: "csrf", sessions: [], email: "parent@example.com" });
  assert.match(account, /href="\/account\/passkeys"[^>]*>Manage passkeys<\/a>/);
  assert.match(account, /href="\/account\/sessions"[^>]*>Every browser signed in to this account<\/a>/);
  assert.match(sessions, /href="\/account"\s*>Account<\/a>/);
  assert.match(sessions, /href="\/account\/passkeys"\s*>Passkeys<\/a>/);
  assert.match(sessions, /No other browsers are signed in.*Sign out everywhere/s);
});

test("session labels identify the current Chromium browser", () => {
  const chromium = "Mozilla/5.0 Chrome/131.0.0.0 Safari/537.36 HeadlessChrome/131.0.0.0";
  assert.equal(browserLabel(chromium), "Chromium");
  const html = sessionsPage({
    csrf: "csrf",
    email: "parent@example.com",
    currentSessionId: "s1",
    currentUserAgent: chromium,
    sessions: [{ id: "s1", user_agent: "" }],
  });
  // The badge, not a parenthetical inside the browser's name: "(this browser)" read as
  // part of the label, so "Chromium (this browser)" and "Safari" were not a column of
  // the same thing.
  assert.match(html, /Chromium <span class="badge badge-active" data-shape="diamond">[\s\S]*?<span class="badge-label">Current session<\/span>/);
  assert.doesNotMatch(html, /a browser that did not say which/);
});

test("session lookup failure is not rendered as an empty session list", () => {
  const html = sessionsPage({ csrf: "csrf", sessions: [], email: "parent@example.com", unavailable: true });
  assert.match(html, /could not load signed-in sessions/i);
  assert.match(html, /role="alert"/);
  assert.doesNotMatch(html, /No other browsers are signed in/);
});

test("secondary device pages provide the same return path", () => {
  const stats = statsPage({ device, family, stats: {}, days: 7 });
  const owner = managedPhonePage({ device, family, isOwner: false });
  for (const html of [stats, owner]) {
    assert.match(html, /aria-label="Phone navigation"/);
    assert.match(html, />Home<\/a>/);
    assert.match(html, />Device status<\/a>/);
  }
  assert.match(stats, />Stats<\/a>/);
  assert.match(stats, /href="\/f\/family-1\/devices\/device-1\/stats"[^>]*aria-current="page"/);
});

test("managed device status exposes a visible, guarded offboarding action", () => {
  const html = devicePage({
    ...common,
    device: { ...device, info: { device_owner: true } },
    policy: { current_revision: 1 },
    revision: { body: { rules: { apps: [] } } },
    usageRows: [],
    commands: [],
  });
  assert.match(html, /name="kind" value="unenroll_device_owner"/);
  assert.match(html, /name="confirmation"/);
  assert.match(html, /restores only settings that Phone Diary recorded/);
});

test("device status offers an explicit signed app-update check", () => {
  const html = devicePage({
    ...common,
    device: { ...device, info: { device_owner: "true" } },
    policy: { current_revision: 1 },
    revision: { body: { rules: { apps: [] } } },
    usageRows: [],
    commands: [],
  });
  assert.match(html, /name="kind" value="check_update"/);
  assert.match(html, />Check for app update</);
  assert.match(html, /signed F-Droid repository/i);
});

test("managed offboarding states explain what the parent should do next", () => {
  const now = Date.parse("2026-12-01T12:00:00Z");
  const cases = [
    [
      { kind: "unenroll_device_owner", state: "queued", expires_at: "2026-12-01T12:10:00Z" },
      /waiting for this phone to check in/i,
    ],
    [{ kind: "unenroll_device_owner", state: "delivered", expires_at: "2026-12-01T12:10:00Z" }, /received by the phone/i],
    [{ kind: "unenroll_device_owner", state: "applied" }, /management removed/i],
    [{ kind: "unenroll_device_owner", state: "rejected", rejection_code: "restore_failed" }, /kept in place/i],
    [{ kind: "unenroll_device_owner", state: "queued", expires_at: "2026-12-01T11:59:00Z" }, /request expired/i],
  ];
  for (const [command, expected] of cases) assert.match(unenrollCommandStatus(command, now).label, expected);
  assert.match(unenrollCommandStatus(cases[0][0], now).detail, /10 minutes|expires/i);
});

test("policy signing errors preserve a direct retry path without backend text", () => {
  const html = policyPage({
    ...common,
    policy: { current_revision: 1 },
    revision: { revision: 1, body: { rules: { apps: [] } } },
    error: "Policy signing is temporarily unavailable. Nothing was published.",
    retryHref: "/f/family-1/devices/device-1/policy",
  });
  assert.match(html, /Nothing was published/);
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/policy">Return to the policy editor and try again<\/a>/);
  assert.doesNotMatch(html, /SQL detail|provider detail|PGRST/);
});

test("advanced managed controls distinguish policy editing from Device Owner removal", () => {
  const html = advancedPolicyPage({
    ...common,
    device: { ...device, info: { device_owner: true } },
    policy: { current_revision: 1 },
    revision: { revision: 1, body: { device_owner: {}, rules: { collection: { required: [] } } } },
  });
  assert.match(html, /does not remove Android Device Owner management/i);
  assert.match(html, /Stop managing this phone/);
});

test("collection gaps provide phone-side recovery and check-in instructions", () => {
  const html = devicePage({
    ...common,
    device: { ...device, info: { device_owner: false } },
    policy: { current_revision: 1 },
    revision: { body: { rules: { apps: [] } } },
    usageRows: [],
    commands: [],
    required: ["notification_text"],
    collectionGaps: { required: ["notification_text"], consent_gaps: ["notification_text"], permission_gaps: [] },
  });
  assert.match(html, /Collection access/);
  assert.match(html, /Enable collection/);
  assert.match(html, /return here and reload|next check-in/i);
});

test("managed status links to remote offboarding and explains that the diary is preserved", () => {
  const html = deviceOwnerPage({ device: { ...device, info: { device_owner: true } }, family, isOwner: true });
  assert.match(html, /Stop managing this phone/);
  assert.match(html, /preserves the diary/i);
  assert.match(html, /#unenroll/);
});
test("error states are announced and offer recovery", () => {
  const html = errorPage({
    heading: "Could not load",
    message: "Try again later.",
    retryHref: "/f/family-1",
    retryLabel: "Reload this family",
  });
  assert.match(html, /role="alert"/);
  assert.match(html, /href="\/f\/family-1">Reload this family<\/a>/);
  assert.match(html, /href="\/">Return to home<\/a>/);
});
