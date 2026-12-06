// @ts-check
import assert from "node:assert/strict";
import test from "node:test";

import * as views from "../src/views.js";

// The Stage 1A exit gate for the portal.
//
// Every page this product shows a parent is rendered here, from `views.js`, with fixtures
// that exercise its populated branches — the pairing square, a rejected revision, a child's
// waiting ask, a home with a fix, an empty family, a refused publish — and the result is
// audited against six rules that a screenshot cannot check and nobody remembers to check
// by hand:
//
//   1. no inline `style=` and no `on…=` handler, because the CSP is `default-src 'self'`
//      and a handler the browser silently drops is a control that does nothing;
//   2. exactly one `<main>` and one `<h1>` per page, because a second main is two documents
//      to a screen reader and a second h1 is two page titles;
//   3. every `<input>`, `<select>` and `<textarea>` has an accessible name — an explicit
//      `<label for>`, a wrapping `<label>`, `aria-label` or `aria-labelledby`;
//   4. every `<form method="post">` carries a `csrf` input, because a mutation without the
//      double-submit token is a request the server must refuse;
//   5. every inline `<svg>` is either decorative (`aria-hidden="true"`) or an image with a
//      name (`role="img"` and a `<title>`);
//   6. the copy talks about "your child", never about "she" — a portal sold to any
//      household that addresses a daughter is a portal writing over half its readers.
//
// It is deliberately offline: the renderers are pure functions over plain data, so this
// runs in the same `node --test test/*.test.mjs` sweep as the rest of the portal units and
// needs no database, no Supabase, no network. `tools/check-ci.sh` and the workflow run that
// sweep, so a new page that breaks one of these fails the build rather than shipping.
//
// A rule is only worth having if it can fail. Each checker has a negative-control test at
// the bottom of this file: a hand-made page that breaks exactly that rule, asserted to be
// caught. That is what keeps the empty `offenders` lists below from meaning "the regex is
// broken".

const NOW = "2026-12-06T18:00:00Z";
const EARLIER = "2026-12-06T17:00:00Z";

const family = { id: "fam1", name: "Winslow household", deletion_state: "active" };
const email = "parent@example.com";
const csrf = "csrf-token";

const device = {
  id: "dev1",
  nickname: "Freya's phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: NOW,
  timezone: "America/Los_Angeles",
  nickname_set_by: "child",
  info: {
    device_owner: "true",
    model: "Pixel 7a",
    sdk_int: 36,
    app_version: "0.14.0",
    timezone: "America/Los_Angeles",
  },
};
const secondDevice = {
  ...device,
  id: "dev2",
  nickname: "Spare phone",
  policy_state: "rejected",
  last_seen_at: null,
};

const policyBody = {
  rules: {
    apps: [
      { package: "com.android.chrome", daily_budget_seconds: 1800 },
      { package: "com.example.chat", daily_budget_seconds: 900 },
    ],
    collection: { required: ["usage", "location"] },
    capture: {
      app_open_seconds: 5,
      screen_text_seconds: 60,
      location_seconds: 900,
      location_providers: ["gps", "network"],
      sync_minutes: 60,
    },
    device_owner: {
      enabled: true,
      hardening_profile: "standard",
      auto_update: true,
      enforcement_mode: "overlay",
      lock_debugging: true,
      lock_factory_reset: false,
      lock_tethering: false,
      restore_system_apps: true,
      curated_update_packages: ["com.jeffers.pantrycraft"],
      allowed_system_apps: ["com.android.camera"],
      hidden_system_apps: ["com.example.game"],
      focus_enabled: true,
      focus_packages: ["com.example.study"],
      focus_start: "15:00",
      focus_end: "17:00",
      bedtime_start: "21:00",
      bedtime_end: "07:00",
      private_dns_host: "dns.example.test",
      vpn_package: "com.example.vpn",
      vpn_lockdown: true,
      vpn_allowlist: ["com.jeffers.phonediary"],
      frp_account_ids: ["parent@example.test"],
    },
  },
};

const revision = {
  revision: 2,
  body: policyBody,
  published_at: EARLIER,
  signing_key_id: "local-dev-1",
};
const policy = { id: "pol1", current_revision: 2, status: "active" };

const capabilities = [
  { capability: "location", state: "granted", checked_at: EARLIER },
  { capability: "location_background", state: "denied", checked_at: EARLIER },
  { capability: "usage_access", state: "granted", checked_at: EARLIER },
  { capability: "notification_access", state: "granted", checked_at: EARLIER },
  // A guard that is off is the page's loudest branch; render it on purpose.
  { capability: "accessibility", state: "denied", checked_at: EARLIER },
];

const installedApps = [
  { package: "com.android.chrome", label: "Chrome", removed: false },
  { package: "com.example.chat", label: "Chat", removed: false },
  { package: "com.example.game", label: "Game", removed: true },
];

const usageRows = [
  { package_name: "com.android.chrome", foreground_seconds: 1800, opens: 4 },
  { package_name: "com.example.chat", foreground_seconds: 600, opens: 2 },
];

const commands = [
  { id: "c1", device_id: "dev1", kind: "pause", state: "pending", issued_at: EARLIER },
  { id: "c2", device_id: "dev1", kind: "bonus_time", state: "applied", issued_at: EARLIER },
];

const asks = [
  {
    id: "req1",
    device_id: "dev1",
    package_name: "com.android.chrome",
    minutes_requested: 15,
    note: "Homework",
    created_at: EARLIER,
    state: "pending",
  },
];

const appLabels = new Map([
  ["com.android.chrome", "Chrome"],
  ["com.example.chat", "Chat"],
]);

const home = {
  latitude: 39.5296,
  longitude: -119.8138,
  radius_m: 150,
  set_at: EARLIER,
};
const homeStatus = {
  devices: [
    {
      device_id: "dev1",
      observed_at: EARLIER,
      sample_age_seconds: 60,
      distance_m: 40,
      accuracy_m: 25,
      precision: "exact",
    },
  ],
};

const common = { device, family, email, csrf };

const sessions = [
  {
    id: "0b7f9d0e-1a2b-4c3d-8e4f-5a6b7c8d9e0f",
    user_agent: "",
    started_at: EARLIER,
    last_seen_at: NOW,
    idle_expires_at: "2026-12-06T18:30:00Z",
  },
  {
    id: "1c8e0f1a-2b3c-4d5e-9f60-6b7c8d9e0f1a",
    user_agent:
      "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) AppleWebKit/605.1.15 Version/18.1 Safari/605.1.15",
    started_at: "2026-12-05T10:00:00Z",
    last_seen_at: EARLIER,
    idle_expires_at: "2026-12-06T17:30:00Z",
  },
];

const stats = {
  timezone: "America/Los_Angeles",
  daily: [
    { local_date: "2026-12-04", app_opens: 12, notifications: 20, locations: 3, screen_texts: 0, events: 35 },
    { local_date: "2026-12-05", app_opens: 18, notifications: 31, locations: 0, screen_texts: 2, events: 51 },
    { local_date: "2026-12-06", app_opens: 7, notifications: 9, locations: 1, screen_texts: 0, events: 17 },
  ],
  mix: { notifications: 60, app_opens: 37, app_changes: 2, locations: 4, screen_texts: 2, other: 0 },
  top_apps: [
    { package: "com.android.chrome", label: "Chrome", seconds: 5400 },
    { package: "com.example.no.label", label: null, seconds: 900 },
  ],
  health: {
    last_event_at: NOW,
    last_sync_at: EARLIER,
    screen_texts: 2,
    blocked_apps: 1,
    unembedded: 0,
  },
};

const screenTime = [
  { date: "2026-12-04", seconds: 3600, reported: true },
  { date: "2026-12-05", seconds: 7200, reported: true },
  { date: "2026-12-06", seconds: null, reported: false },
];

const diaryEntries = [
  {
    package: "com.example.chat",
    group_key: "thread-1",
    category: "notification",
    updates: 3,
    latest_at: NOW,
    latest: {
      title: "Mum",
      text: "Dinner at seven",
      channel_id: "messages",
      sub_text: "1 new message",
    },
  },
  {
    package: "com.android.chrome",
    group_key: null,
    category: "notification",
    updates: 1,
    latest_at: EARLIER,
    latest: { title: "Weather", text: null, channel_id: "alerts" },
  },
];

const activity = [
  { event_type: "APP_FOREGROUND_ENDED", package: "com.android.chrome", label: "Chrome", duration_seconds: 3900, observed_at: NOW },
  { event_type: "SCREEN_TEXT", package: "com.example.chat", label: "Chat", text: "Dinner at seven", truncated: false, observed_at: EARLIER },
];

/**
 * The frame every full page is rendered in, exactly as a route composes it.
 *
 * @param {string} body
 * @param {Record<string, any>} [options]
 */
const frame = (body, options = {}) =>
  views.layout({
    title: "Phone Diary",
    body,
    email,
    familyId: family.id,
    current: "overview",
    pendingAsksCount: 2,
    ...options,
  });

/**
 * Every render in the audit.
 *
 * `source` is the `views.js` export it came from, so the coverage test at the bottom can
 * refuse a page function that nobody rendered here. A page with distinct branches gets one
 * entry per branch: the empty family and the populated one, the applied revision and the
 * refused one, a search that matched and one that did not.
 */
const RENDERS = [
  { source: "signInPage", name: "sign-in", html: frame(views.signInPage({ csrf })) },
  {
    source: "signInPage",
    name: "sign-in without email",
    html: frame(views.signInPage({ csrf, emailSignIn: false, passkeysAvailable: true })),
  },
  {
    source: "signInPage",
    name: "sign-in with the development password",
    html: frame(views.signInPage({ csrf, passwordLogin: true, error: "That link has expired." })),
  },
  { source: "signOutPage", name: "sign-out", html: frame(views.signOutPage({ csrf, email })) },
  { source: "fragmentCallbackPage", name: "signing-you-in", html: frame(views.fragmentCallbackPage({ csrf })) },
  {
    source: "managedPhonePage",
    name: "managed-phone",
    html: frame(views.managedPhonePage({ device, family, email }), { current: "status" }),
  },
  {
    source: "accountPage",
    name: "account",
    html: frame(
      views.accountPage({
        email,
        providers: ["google"],
        hasEmailIdentity: false,
        passkeys: 2,
        currentUserAgent:
          "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36",
      }),
      { current: "account" },
    ),
  },
  {
    source: "passkeysPage",
    name: "passkeys",
    html: frame(
      views.passkeysPage({
        csrf,
        email,
        passkeys: [{ id: "k1", friendly_name: "Pixel", created_at: EARLIER, last_used_at: NOW }],
      }),
      { current: "passkeys" },
    ),
  },
  {
    source: "noFamilyPage",
    name: "choose-a-family",
    html: frame(views.noFamilyPage({ families: [{ id: "fam2", name: "Second household", role: "parent" }], email })),
  },
  { source: "startPage", name: "start", html: frame(views.startPage({ csrf }), { familyId: "" }) },
  {
    source: "joinPage",
    name: "join",
    html: frame(views.joinPage({ csrf, token: "invite-token-value" }), { familyId: "" }),
  },
  {
    source: "sessionsPage",
    name: "sessions",
    html: frame(
      views.sessionsPage({
        csrf,
        email,
        sessions,
        currentSessionId: sessions[0].id,
        currentUserAgent:
          "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36",
        notice: "session-ended",
      }),
      { current: "sessions" },
    ),
  },
  {
    source: "familyUnavailablePage",
    name: "family-unavailable",
    html: frame(views.familyUnavailablePage({ email, state: "pending_deletion" }), { familyId: "" }),
  },
  {
    source: "deviceOwnerPage",
    name: "device-owner",
    html: frame(views.deviceOwnerPage({ device, family, email, isOwner: true })),
  },
  {
    source: "deviceOwnerPage",
    name: "device-owner before provisioning",
    html: frame(views.deviceOwnerPage({ device, family, email, isOwner: false })),
  },
  {
    source: "overviewPage",
    name: "overview",
    html: frame(
      views.overviewPage({
        devices: [device, secondDevice],
        usage: {
          dev1: { seconds: 3600, basis: "today", paired_at: "2026-12-01T12:00:00Z" },
          dev2: { seconds: 900, basis: "since_pairing", paired_at: "2026-12-06T12:00:00Z" },
        },
        topByDevice: { dev1: [{ package: "com.android.chrome", label: "Chrome", seconds: 1800 }] },
        family,
        email,
        csrf,
        asks,
        appLabels,
        guardOff: [{ id: "dev1", nickname: device.nickname, checkedAt: EARLIER }],
        guardByDevice: { dev1: { event_type: "GUARD_DISABLED", observed_at: EARLIER } },
        pairingCode: "ABCDEFGH",
        pairingExpiresAt: NOW,
        inviteLink: "https://portal.example.test/join/invite-token-value",
        inviteExpiresAt: NOW,
        home,
        homeStatus,
        newestFix: { observed_at: EARLIER, accuracy_m: 25 },
        notice: "home-set",
      }),
    ),
  },
  {
    source: "overviewPage",
    name: "overview without a phone",
    html: frame(
      views.overviewPage({
        devices: [],
        usage: {},
        family,
        email,
        csrf,
        pairingError: "A code could not be issued just now. Try again.",
        home: null,
        homeStatus: { devices: [] },
        newestFix: null,
      }),
    ),
  },
  {
    source: "devicePage",
    name: "device",
    html: frame(
      views.devicePage({
        ...common,
        policy,
        revision,
        usageRows,
        usageDate: "2026-12-06",
        usageOnlyApps: ["com.example.no.label"],
        usage: { seconds: 3600, basis: "today" },
        commands,
        ack: { result: "rejected", revision: 2, acknowledged_at: EARLIER, reason_code: "unsupported_package" },
        timeRequests: asks,
        collectionGaps: { required: ["usage", "location"], permission_gaps: ["location_background", "notification_access"] },
        location: {
          available: true,
          latitude: 39.5296,
          longitude: -119.8138,
          accuracy_m: 25,
          provider: "gps",
          precision: "exact",
          observed_at: EARLIER,
          fix_age_seconds: 60,
        },
        restoreCode: { code: "1234567890", expiresAt: NOW },
        capture: { retention_days: 30, blocked: ["com.example.game"] },
        installedApps,
        capabilities,
        required: ["usage", "location"],
        notice: "command-sent",
      }),
    ),
  },
  {
    source: "devicePage",
    name: "device that never checked in",
    html: frame(
      views.devicePage({
        ...common,
        device: { ...device, last_seen_at: null, policy_state: "none", nickname_set_by: "" },
        policy: null,
        revision: null,
        usageRows: [],
        commands: [],
        collectionGaps: null,
        collectionGapsUnavailable: true,
        location: null,
        capture: null,
        installedApps: [],
        capabilities: [],
        required: [],
        usage: { seconds: 0, basis: "today" },
      }),
    ),
  },
  {
    source: "policyPage",
    name: "policy",
    html: frame(
      views.policyPage({
        ...common,
        policy,
        revision,
        installedApps,
        usageOnlyApps: ["com.example.no.label"],
        flash: "Saved as revision 2. The phone picks this up on its next check-in.",
      }),
    ),
  },
  {
    source: "policyPage",
    name: "policy with a refused publish",
    html: frame(
      views.policyPage({
        ...common,
        policy,
        revision,
        installedApps,
        q: "chrom",
        error: "That form expired, so nothing was changed. Try again.",
        problems: [{ field: "minutes_com_android_chrome", code: "range" }],
        draftBody: policyBody,
        draft: new Map([
          ["pick_com_android_chrome", "on"],
          ["minutes_com_android_chrome", "9999"],
        ]),
      }),
    ),
  },
  {
    source: "advancedPolicyPage",
    name: "advanced collection",
    html: frame(
      views.advancedPolicyPage({
        ...common,
        policy,
        revision,
        flash: "Saved. The phone picks this up on its next check-in.",
      }),
    ),
  },
  {
    source: "advancedPolicyPage",
    name: "advanced collection with a refused bedtime",
    html: frame(
      views.advancedPolicyPage({
        ...common,
        policy,
        revision,
        error: "That did not save. Try again.",
        problems: [{ field: "device_owner_bedtime_end", code: "same-time" }],
        draftBody: policyBody,
        draft: new Map([["device_owner_bedtime_start", "07:00"], ["device_owner_bedtime_end", "07:00"]]),
      }),
    ),
  },
  {
    source: "requestsPage",
    name: "requests",
    html: frame(
      views.requestsPage({
        family,
        commands,
        devices: [device, secondDevice],
        email,
        csrf,
        asks,
        appLabels,
        notice: "time-request-approved",
      }),
    ),
  },
  {
    source: "reportsPage",
    name: "reports",
    html: frame(
      views.reportsPage({
        family,
        devices: [device, secondDevice],
        totals: new Map(
          /** @type {[string, Record<string, number>][]} */ ([
            ["dev1", { "2026-12-04": 3600, "2026-12-05": 7200 }],
            ["dev2", {}],
          ]),
        ),
        dates: ["2026-12-04", "2026-12-05", "2026-12-06", "2026-12-07"],
        days: 7,
        email,
        csrf,
      }),
    ),
  },
  {
    source: "statsPage",
    name: "stats",
    html: frame(views.statsPage({ device, stats, family, email, days: 7, screenTime })),
  },
  {
    source: "statsPage",
    name: "stats with an empty week",
    html: frame(
      views.statsPage({
        device,
        stats: { timezone: "America/Los_Angeles", daily: [], mix: {}, top_apps: [], health: {} },
        family,
        email,
        days: 7,
        screenTime: [],
      }),
    ),
  },
  {
    source: "diaryPage",
    name: "diary",
    html: frame(
      views.diaryPage({
        ...common,
        entries: diaryEntries,
        activity,
        page: 2,
        entriesHasNext: true,
      }),
    ),
  },
  {
    source: "diaryPage",
    name: "diary search with results",
    html: frame(
      views.diaryPage({
        ...common,
        entries: diaryEntries,
        activity,
        search: {
          q: "in:chat dinner",
          results: [
            {
              id: "e1",
              package: "com.example.chat",
              label: "Chat",
              title: "Mum",
              snippet: "Dinner at <mark>seven</mark>",
              observed_at: NOW,
              score: 0.9,
              mode: "semantic",
            },
          ],
          total: 1,
          described: "in Chat, “dinner”",
          mode: "semantic",
          page: 1,
          pageSize: 25,
        },
      }),
    ),
  },
  {
    source: "diaryPage",
    name: "diary search that matched nothing",
    html: frame(
      views.diaryPage({
        ...common,
        entries: [],
        activity: [],
        search: {
          q: "in:chat unicorns",
          results: [],
          total: 0,
          described: "in Chat, “unicorns”",
          page: 1,
          pageSize: 25,
          recovery: [{ label: "Search the whole diary", q: "" }],
        },
      }),
    ),
  },
  {
    source: "errorPage",
    name: "error",
    html: frame(
      views.errorPage({
        heading: "That page is not here",
        message: "The link may be old, or the phone may have been removed.",
        retryHref: `/f/${family.id}`,
        links: [{ href: "/account", label: "Your account" }],
      }),
    ),
  },
  { source: "notFoundPage", name: "not-found", html: frame(views.notFoundPage({ signedIn: true })) },
  {
    source: "serverErrorPage",
    name: "server-error",
    html: frame(views.serverErrorPage({ requestId: "req-1", retryHref: `/f/${family.id}`, signedIn: true })),
  },

  // Fragments are rendered too: they are inserted into pages the audit renders above, and
  // a fragment can carry a form, a control or a drawing that the surrounding page never
  // owns. They are not pages, so the one-main/one-h1 rule does not apply to them.
  {
    source: null,
    name: "fragment: pairing panel with a code",
    fullPage: false,
    html: views.pairingPanel({ csrf, familyId: family.id, code: "ABCDEFGH", expiresAt: NOW }),
  },
  {
    source: null,
    name: "fragment: pairing panel without a code",
    fullPage: false,
    html: views.pairingPanel({ csrf, familyId: family.id }),
  },
  {
    source: null,
    name: "fragment: home set",
    fullPage: false,
    html: views.homePanel({ csrf, familyId: family.id, home, newestFix: null, notice: "" }),
  },
  {
    source: null,
    name: "fragment: home to be set from the last fix",
    fullPage: false,
    html: views.homePanel({ csrf, familyId: family.id, home: null, newestFix: { observed_at: EARLIER, accuracy_m: 25 } }),
  },
  {
    source: null,
    name: "fragment: invite link",
    fullPage: false,
    html: views.invitePanel({
      csrf,
      familyId: family.id,
      link: "https://portal.example.test/join/invite-token-value",
      expiresAt: NOW,
    }),
  },
  { source: null, name: "fragment: sign-out form", fullPage: false, html: views.signOutForm(csrf) },
  {
    source: null,
    name: "fragment: live device summary",
    fullPage: false,
    html: views.deviceLiveFragment({
      device,
      family,
      usageRows,
      usageDate: "2026-12-06",
      usageIsToday: true,
      usage: { seconds: 3600, basis: "today" },
      commands,
      installedApps,
      refreshUrl: `/f/${family.id}/devices/${device.id}/live`,
    }),
  },
];

// ---------------------------------------------------------------------------
// The five rules
// ---------------------------------------------------------------------------

/**
 * A start tag's attributes, lower-cased.
 *
 * Values are read from quoted or bare attributes; the tag's own name ends up in the map
 * too, which is harmless because every lookup is by a real attribute name. This portal is
 * generated by template literals with escaped values, so a `>` inside an attribute is
 * always `&gt;` and `[^>]*` is enough to find the end of a tag.
 *
 * @param {string} tag
 * @returns {Map<string, string>}
 */
function attributes(tag) {
  const found = new Map();
  for (const match of tag.matchAll(/([a-zA-Z_:][-a-zA-Z0-9_:.]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>=`]+)))?/g)) {
    const [, name, doubleQuoted, singleQuoted, bare] = match;
    found.set(name.toLowerCase(), doubleQuoted ?? singleQuoted ?? bare ?? "");
  }
  return found;
}

/**
 * Every `style=` and `on…=` in the document.
 *
 * `style` is matched whether quoted or not, because the CSP drops both; `on…` is limited to
 * a quote after the `=` so prose that happens to contain `on…=` is not a finding.
 *
 * @param {string} html
 * @returns {string[]}
 */
function inlineViolations(html) {
  /** @type {string[]} */
  const found = [];
  for (const match of html.matchAll(/\sstyle\s*=/gi)) {
    found.push(`inline style at ${excerpt(html, match.index ?? 0)}`);
  }
  for (const match of html.matchAll(/\son[a-z]+\s*=\s*["']/gi)) {
    found.push(`inline event handler ${match[0].trim()} at ${excerpt(html, match.index ?? 0)}`);
  }
  return found;
}

/**
 * How many of a tag a document has, as a start-tag count.
 *
 * @param {string} html
 * @param {string} name
 */
function countOf(html, name) {
  return (html.match(new RegExp(`<${name}\\b`, "gi")) ?? []).length;
}

/**
 * Controls with no accessible name.
 *
 * A control is named by `aria-label`, by `aria-labelledby`, by an explicit `<label for>`
 * pointing at its id, or by sitting inside a `<label>` (the implicit association; the
 * checkbox rows on these pages use it and it is exactly as binding as `for=`). A hidden
 * input is not a control a person operates, so it is not expected to have a label — its
 * presence is governed by the CSRF rule instead.
 *
 * @param {string} html
 * @returns {string[]}
 */
function unlabelledControls(html) {
  /** @type {string[]} */
  const found = [];
  const labelSpans = [...html.matchAll(/<label\b[^>]*>[\s\S]*?<\/label>/gi)].map((match) => ({
    start: match.index ?? 0,
    end: (match.index ?? 0) + match[0].length,
  }));
  const labelTargets = new Set(
    [...html.matchAll(/<label\b[^>]*>/gi)]
      .map((match) => attributes(match[0]).get("for"))
      .filter((value) => Boolean(value)),
  );

  for (const tagName of ["input", "select", "textarea"]) {
    for (const match of html.matchAll(new RegExp(`<${tagName}\\b[^>]*>`, "gi"))) {
      const index = match.index ?? 0;
      const attrs = attributes(match[0]);
      if (tagName === "input" && (attrs.get("type") ?? "").toLowerCase() === "hidden") continue;
      if (attrs.get("aria-label") || attrs.get("aria-labelledby")) continue;
      const id = attrs.get("id");
      if (id && labelTargets.has(id)) continue;
      if (labelSpans.some((span) => index > span.start && index < span.end)) continue;
      found.push(
        `<${tagName}${id ? ` id="${id}"` : attrs.get("name") ? ` name="${attrs.get("name")}"` : ""}> at ${excerpt(html, index)}`,
      );
    }
  }
  return found;
}

/**
 * POST forms whose body carries no `csrf` input.
 *
 * @param {string} html
 * @returns {string[]}
 */
function formsWithoutCsrf(html) {
  /** @type {string[]} */
  const found = [];
  for (const match of html.matchAll(/<form\b[^>]*>/gi)) {
    const attrs = attributes(match[0]);
    if ((attrs.get("method") ?? "").toLowerCase() !== "post") continue;
    const bodyStart = (match.index ?? 0) + match[0].length;
    const bodyEnd = html.indexOf("</form>", bodyStart);
    const body = html.slice(bodyStart, bodyEnd === -1 ? undefined : bodyEnd);
    const hasCsrf = [...body.matchAll(/<input\b[^>]*>/gi)].some(
      (input) => attributes(input[0]).get("name") === "csrf",
    );
    if (!hasCsrf) {
      found.push(`form ${attrs.get("action") ?? "(no action)"} at ${excerpt(html, match.index ?? 0)}`);
    }
  }
  return found;
}

/**
 * SVGs that are neither hidden nor named.
 *
 * The drawing is either decoration (`aria-hidden="true"`, which removes it from the
 * accessibility tree entirely) or an image: `role="img"` plus a `<title>`. The charts and
 * the pairing square both carry a `<title>`, so a new drawing has one obvious way to
 * comply.
 *
 * @param {string} html
 * @returns {string[]}
 */
function unnamedSvgs(html) {
  /** @type {string[]} */
  const found = [];
  for (const match of html.matchAll(/<svg\b[^>]*>/gi)) {
    const attrs = attributes(match[0]);
    if ((attrs.get("aria-hidden") ?? "").toLowerCase() === "true") continue;
    const bodyStart = (match.index ?? 0) + match[0].length;
    const bodyEnd = html.indexOf("</svg>", bodyStart);
    const body = html.slice(bodyStart, bodyEnd === -1 ? undefined : bodyEnd);
    const problems = [];
    if (attrs.get("role") !== "img") problems.push("no role=\"img\"");
    if (!/<title\b/i.test(body)) problems.push("no <title>");
    if (problems.length) found.push(`svg at ${excerpt(html, match.index ?? 0)}: ${problems.join(", ")}`);
  }
  return found;
}

/**
 * The few characters around a finding, so a failure names the place rather than the page.
 *
 * @param {string} html
 * @param {number} index
 */
function excerpt(html, index) {
  const start = Math.max(0, index - 30);
  return JSON.stringify(html.slice(start, Math.min(html.length, index + 90)).replace(/\s+/g, " "));
}

/**
 * Rule 6: the copy addresses the reader's child, not a daughter.
 *
 * The portal was written about one imaginary child and it leaked into the sentences: a
 * phone confirmed "her" limits, a mirror said what was collected "on her phone", a mirror
 * line said the child had consented "herself". A parent of a son reads every one of those
 * as a page written for someone else — and the audience this product is for is any
 * household, not the one the first draft pictured. The rule is the pronoun list, scanned
 * over the whole render (visible text *and* the names in `aria-label`/`title`, because a
 * screen reader hears those too), with `<style>`, `<script>` and HTML comments removed:
 * the stylesheet's comments talk about a hypothetical parent, and that is not copy.
 *
 * @param {string} html
 * @returns {string[]}
 */
function genderedCopy(html) {
  const text = html
    .replace(/<style\b[^>]*>[\s\S]*?<\/style>/gi, " ")
    .replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi, " ")
    .replace(/<!--[\s\S]*?-->/g, " ");
  /** @type {string[]} */
  const found = [];
  for (const match of text.matchAll(/\b(she|her|hers|herself)\b/gi)) {
    found.push(`${match[0]} in ${excerpt(text, match.index ?? 0)}`);
  }
  return found;
}

/** @param {(html: string) => string[]} rule */
function auditPages(rule) {
  /** @type {string[]} */
  const failures = [];
  for (const render of RENDERS) {
    const found = rule(render.html);
    if (found.length) failures.push(`${render.name}: ${found.join("; ")}`);
  }
  return failures;
}

// ---------------------------------------------------------------------------
// The rules, asserted over every render
// ---------------------------------------------------------------------------

test("no page carries an inline style or an inline event handler", () => {
  assert.deepEqual(auditPages(inlineViolations), [], "the CSP is default-src 'self'; these would be dropped");
});

test("every page has exactly one main and one h1", () => {
  /** @type {string[]} */
  const failures = [];
  for (const render of RENDERS) {
    if (render.fullPage === false) continue;
    const mains = countOf(render.html, "main");
    const headings = countOf(render.html, "h1");
    if (mains !== 1 || headings !== 1) {
      failures.push(`${render.name}: ${mains} <main>, ${headings} <h1>`);
    }
  }
  assert.deepEqual(failures, []);
});

test("every control has a name a screen reader can announce", () => {
  assert.deepEqual(auditPages(unlabelledControls), []);
});

test("every POST form carries its CSRF token", () => {
  assert.deepEqual(auditPages(formsWithoutCsrf), []);
});

test("every inline SVG is hidden or a named image", () => {
  const failures = auditPages(unnamedSvgs);
  // There is at least one drawing in the audit — the pairing square and the three stats
  // charts — or rule 5 would be vacuously true.
  const drawings = RENDERS.reduce((total, render) => total + countOf(render.html, "svg"), 0);
  assert.ok(drawings >= 4, `expected the audit to render the inline drawings, found ${drawings}`);
  assert.deepEqual(failures, []);
});

test("the copy talks about your child, never about her", () => {
  assert.deepEqual(auditPages(genderedCopy), [], "a portal for any household cannot address a daughter");
});

// ---------------------------------------------------------------------------
// Coverage: a page nobody renders is a page nobody audits
// ---------------------------------------------------------------------------

test("every page function in views.js is rendered and audited", () => {
  const exportedPages = Object.entries(views)
    .filter(([name, value]) => name.endsWith("Page") && typeof value === "function")
    .map(([name]) => name);
  const audited = new Set(RENDERS.map((render) => render.source).filter(Boolean));
  const missing = exportedPages.filter((name) => !audited.has(name));
  assert.deepEqual(missing, [], "add the new page to RENDERS so the exit gate covers it");
});

test("the audit renders the populated branches, not just the empty ones", () => {
  // If a fixture stops producing content, the rules above pass by checking nothing. These
  // are the counts that prove the renders above are real pages: forms, controls, drawings.
  const html = RENDERS.map((render) => render.html).join("\n");
  assert.ok(countOf(html, "form") >= 25, "the audit should walk the pages' forms");
  assert.ok(countOf(html, "input") >= 60, "the audit should walk the pages' controls");
  assert.ok(countOf(html, "svg") >= 4, "the audit should walk the pairing square and the charts");
  assert.ok(countOf(html, "table") >= 15, "the audit should walk the pages' tables");
});

// ---------------------------------------------------------------------------
// Negative controls — each rule fails when it should
// ---------------------------------------------------------------------------

const broken = {
  style: '<main><h1>t</h1><div style="color: red">x</div></main>',
  handler: "<main><h1>t</h1><button onclick=\"alert('x')\">x</button></main>",
  twoMains: "<main><h1>one</h1></main><main><h1>two</h1></main>",
  noH1: "<main><h2>subtitle only</h2></main>",
  unlabelled: '<main><h1>t</h1><input name="q"><select name="days"></select></main>',
  unlabelledTextarea: "<main><h1>t</h1><textarea name=\"raw_body\"></textarea></main>",
  formNoCsrf: '<form method="post" action="/x"><input name="a" aria-label="A"></form>',
  svgNoName: "<svg viewBox=\"0 0 10 10\"><rect width=\"1\" height=\"1\"/></svg>",
  svgNoTitle: "<svg role=\"img\" viewBox=\"0 0 10 10\"><rect width=\"1\" height=\"1\"/></svg>",
};

test("negative control: the inline-style and handler rule bites", () => {
  assert.equal(inlineViolations(broken.style).length, 1);
  assert.equal(inlineViolations(broken.handler).length, 1);
  assert.deepEqual(inlineViolations("<main class=\"style-guide\"><h1>t</h1></main>"), []);
});

test("negative control: the one-main/one-h1 rule bites", () => {
  assert.equal(countOf(broken.twoMains, "main"), 2);
  assert.equal(countOf(broken.twoMains, "h1"), 2);
  assert.equal(countOf(broken.noH1, "h1"), 0);
});

test("negative control: the control-name rule bites", () => {
  assert.equal(unlabelledControls(broken.unlabelled).length, 2);
  assert.equal(unlabelledControls(broken.unlabelledTextarea).length, 1);
  // A wrapping label and an explicit for= both count.
  assert.deepEqual(unlabelledControls('<label for="q">Q</label><input id="q" name="q">'), []);
  assert.deepEqual(unlabelledControls('<label>Q<input name="q"></label>'), []);
  assert.deepEqual(unlabelledControls('<input name="q" aria-label="Search">'), []);
  // A hidden input is not a control.
  assert.deepEqual(unlabelledControls('<input type="hidden" name="csrf" value="t">'), []);
});

test("negative control: the CSRF rule bites", () => {
  assert.equal(formsWithoutCsrf(broken.formNoCsrf).length, 1);
  assert.equal(
    formsWithoutCsrf('<form method="post" action="/x"><input type="hidden" name="csrf" value="t"></form>').length,
    0,
  );
  // A GET form carries no token and needs none.
  assert.equal(formsWithoutCsrf('<form method="get" action="/search"><input name="q"></form>').length, 0);
});

test("negative control: the SVG rule bites", () => {
  assert.equal(unnamedSvgs(broken.svgNoName).length, 1);
  assert.equal(unnamedSvgs(broken.svgNoTitle).length, 1);
  assert.deepEqual(unnamedSvgs('<svg aria-hidden="true"><rect/></svg>'), []);
  assert.deepEqual(unnamedSvgs('<svg role="img"><title>Screen time</title><rect/></svg>'), []);
});

test("negative control: the gendered-copy rule bites", () => {
  assert.equal(genderedCopy("<main><h1>t</h1><p>Her phone confirmed it.</p></main>").length, 1);
  // A name a screen reader reads out of an attribute is copy too.
  assert.equal(genderedCopy('<main><h1>t</h1><p aria-label="her limits">x</p></main>').length, 1);
  assert.equal(genderedCopy("<main><h1>t</h1><p>The child consented herself.</p></main>").length, 1);
  // A stylesheet's comments are not copy, and a word that merely contains the letters is
  // not a pronoun: rule 6 has to be quiet on the stylesheet and on "there"/"other".
  assert.deepEqual(
    genderedCopy("<style>/* she answered the ask */</style><main><h1>t</h1><p>Other phones are there.</p></main>"),
    [],
  );
});
