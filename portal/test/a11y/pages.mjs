// @ts-check
// Every page the accessibility gates render, in one place.
//
// The offline audit (`../a11y-csp-audit.test.mjs`) checks the markup's structure, and the
// two browser layers (`axe.test.mjs`, `pa11y.test.mjs`) check what a real engine makes of
// the same markup. Three gates over three separate fixture lists would each pass while the
// fourth list rotted, so the list lives here: a page added to RENDERS is audited by all of
// them, and a page nobody renders fails the audit's coverage test.
//
// `source` is the `views.js` export the render came from, so that coverage test can refuse
// a page function nobody rendered. A page with distinct branches gets one entry per
// branch: the empty family and the populated one, the applied revision and the refused one.

import { provisioningQrSvg, zeroTouchPayload } from "../../src/lib/provision-qr.js";
import { screenSnapshotPage } from "../../src/lib/diary-view.js";
import { runWithLocale } from "../../src/i18n/index.js";
import * as views from "../../src/views.js";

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
    collection: { required: ["usage", "location", "file_system"] },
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
      vpn_signer_sha256: "AA:BB:CC:DD",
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

const calendarRevision = {
  ...revision,
  body: {
    ...policyBody,
    device_owner: {
      ...policyBody.device_owner,
      calendar: {
        v: 1,
        source: "school_district",
        imported_at: "2026-08-01T12:00:00.000Z",
        early_release_end: "12:30",
        exceptions: [
          { kind: "no_school", start: "2026-11-26", end: "2026-11-27", start_time: null, end_time: null, summary: "Thanksgiving Holiday" },
          { kind: "early_release", start: "2026-12-11", end: "2026-12-11", start_time: "11:30", end_time: "12:30", summary: "Early Release Day" },
          { kind: "summer_break", start: "2027-06-10", end: "2027-08-18", start_time: null, end_time: null, summary: "Summer Break" },
        ],
      },
    },
  },
};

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

// The snapshot route uses UUID-shaped identifiers even though the other page fixtures use
// short IDs. Keep these facts representative of the route's validated input: the page must
// expose the SVG and its mode links, while the recorded text and JSON remain readable when
// JavaScript is disabled.
const snapshotFamily = { ...family, id: "11111111-2222-4333-8444-555555555555" };
const snapshotDevice = {
  ...device,
  id: "22222222-3333-4444-8555-666666666666",
  family_id: snapshotFamily.id,
  nickname: "Robin's phone",
};
const snapshotEventId = "33333333-4444-4555-8666-777777777777";
const screenSnapshot = {
  observed_at: EARLIER,
  expires_at: "2026-12-07T18:00:00Z",
  screen_text: "Homework plan: read chapter 4 & submit by 7:00",
  snapshot: {
    width: 360,
    height: 720,
    theme: "light",
    screen_text: "Homework plan: read chapter 4 & submit by 7:00",
    nodes: [
      { name: "TextView", attrs: { x: 24, y: 32, width: 300, height: 48, text: "Homework plan" } },
      { name: "Button", attrs: { x: 24, y: 112, width: 180, height: 52, text: "Submit" } },
    ],
  },
};

/** @param {string} locale */
const screenSnapshotRender = (locale) =>
  runWithLocale(locale, () =>
    frame(
      screenSnapshotPage({
        device: snapshotDevice,
        snapshot: screenSnapshot,
        backHref: `/f/${snapshotFamily.id}/devices/${snapshotDevice.id}/diary`,
        snapshotHref: `/f/${snapshotFamily.id}/devices/${snapshotDevice.id}/diary/${snapshotEventId}/snapshot`,
        mode: "schematic",
      }),
      { familyId: snapshotFamily.id, current: "diary" },
    ),
  );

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
      title: "Parent",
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
// A real square for the audit: the zero-touch page's second state exists to be looked at,
// and an empty `<div class="pair-qr">` would audit a page nobody can reach. It is drawn
// from the whole provisioning document — the 640-byte one, a version-20 symbol — because
// that is what the page actually shows, and the size is the part a reader notices.
const provisionQr = provisioningQrSvg(
  zeroTouchPayload({
    portalUrl: "https://portal.example.test",
    supabaseUrl: "https://backend.example.test",
    token: "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q",
    nickname: "Casey's phone",
    downloadUrl: "https://fdroid.example.test/repo/com.jeffers.phonediary.apk",
    signerChecksum: "T3vcIJLEhW_sRl-Xw2r-cD--okc9YyjgiH5QpAuNdyM",
  }),
);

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
// A verification bundle shaped like `rpc_verification_bundle_v1`'s answer, so the
// "Proof & integrity" page is rendered from the same facts a real export carries.
const verificationBundle = {
  v: 1,
  kind: "phone-diary-verification-bundle",
  family: { id: family.id, name: family.name, deletion_state: "active" },
  role: "viewer",
  audit: {
    chain: { seq: 412, head_hash: "a1".repeat(32) },
    total_entries: 412,
    truncated: false,
    entries: [],
    sensitive_reads: [
      { id: "r1", action: "READ_SENSITIVE_DATA", actor_id: "u1", target_id: device.id, detail: { category: "diary", rows: 3 }, created_at: NOW },
      { id: "r2", action: "READ_SENSITIVE_DATA", actor_id: "u1", target_id: device.id, detail: { category: "location", rows: 12 }, created_at: EARLIER },
    ],
  },
  devices: [
    {
      id: device.id,
      nickname: device.nickname,
      key_fingerprint: "sha256:0123456789abcdef",
      public_key_pem: "-----BEGIN PUBLIC KEY-----",
      attestation_level: "strongbox",
      enrollment_state: "active",
      created_at: EARLIER,
    },
  ],
  device_chains: [],
  sync_proofs: [],
  policies: [
    { device_id: device.id, revision: 11, signing_key_id: "local-dev-1", parent_cosignature: null },
    { device_id: device.id, revision: 12, signing_key_id: "local-dev-1", parent_cosignature: { scheme: "ed25519" } },
  ],
  parent_keys: [],
  custody: { enforced: true },
  witness: { checkpoints: [{ seq: 7, checkpoint_sha256: "b2".repeat(32), created_text: NOW }] },
};

export const RENDERS = [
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
  {
    source: "magicLinkPage",
    name: "finish-signing-in",
    html: frame(
      views.magicLinkPage({
        csrf,
        tokenHash: "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        type: "magiclink",
      }),
    ),
  },
  {
    source: "managedPhonePage",
    name: "managed-phone",
    html: frame(views.managedPhonePage({ device, family, email }), { current: "status" }),
  },
  {
    source: "schoolCalendarPage",
    name: "school calendar with an imported year",
    html: frame(
      views.schoolCalendarPage({
        device,
        family,
        revision: calendarRevision,
        email,
        csrf,
        flash: "Calendar imported into the signed policy. The phone applies it on its next check-in.",
      }),
      { current: "calendar" },
    ),
  },
  {
    source: "schoolCalendarPage",
    name: "school calendar that could not be imported",
    html: frame(
      views.schoolCalendarPage({
        device,
        family,
        revision,
        email,
        csrf,
        error: "That calendar could not be imported.",
        problems: [
          "That is not an iCalendar file: it has no BEGIN:VCALENDAR line.",
          "That calendar is incomplete: it has no END:VCALENDAR line. Download it again.",
        ],
        draftIcs: "BEGIN:VCALENDAR",
        draftEarlyEnd: "12:30",
      }),
      { current: "calendar" },
    ),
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
        // The overview draws the pause bar from the same RPC the release page reads, so the
        // render carries a release: without it the bar is absent from every audit and every
        // golden, and the one card this page gained would be the one card nothing looks at.
        release: {
          gate: { legal: true, storage: true, enabled: true },
          role: "owner",
          pause: null,
          devices: [],
        },
      }),
    ),
  },
  {
    source: "release03Page",
    name: "autonomy before the sign-offs",
    html: frame(
      views.release03Page({
        family,
        email,
        csrf,
        role: "owner",
        gate: { legal: false, storage: false, enabled: false },
        pause: null,
        // A gated family still has a phone, and the parts of the page that are not gated —
        // the trust ladder and the graduation manifest — are still here. Rendering the
        // empty household instead would make this the one page in the suite with nothing
        // to click, and the zero-JS audit is right to call that a dead end.
        devices: [
          {
            ...device,
            trust_level: null,
            graduated: false,
            requests: [],
            artifacts: [],
            history: [],
          },
        ],
      }),
    ),
  },
  {
    source: "release03Page",
    name: "autonomy with a live pause and a graduated phone",
    html: frame(
      views.release03Page({
        family,
        email,
        csrf,
        role: "owner",
        gate: { legal: true, storage: true, enabled: true },
        pause: { id: "p1", reason: "dinner", paused_at: EARLIER, expires_at: NOW, device_count: 1 },
        devices: [
          {
            ...device,
            trust_level: "balanced",
            graduated: false,
            requests: [
              { id: "r1", kind: "photo", state: "pending", requested_at: EARLIER, expires_at: NOW },
            ],
            artifacts: [
              { id: "a1", kind: "photo", duration_seconds: 12.5, created_at: NOW, expires_at: NOW },
            ],
            history: [
              { from_level: "guided", to_level: "balanced", recorded_at: EARLIER, note: "" },
            ],
          },
          {
            ...secondDevice,
            id: "dev2",
            nickname: "Spare phone",
            trust_level: "graduated",
            graduated: true,
            requests: [],
            artifacts: [],
            history: [
              { from_level: "autonomous", to_level: "graduated", recorded_at: EARLIER, note: "handed back" },
            ],
          },
        ],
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
    // The branch a phone shows once it has registered an offline code: a form, a label, and
    // a sentence about the wait. Rendered separately so the audit sees it at all — the
    // ordinary device fixtures above pass no status and therefore no section.
    source: "devicePage",
    name: "device with an offline parent code",
    html: frame(
      views.devicePage({
        ...common,
        policy,
        revision,
        usageRows,
        usageDate: "2026-12-06",
        commands,
        breakglass: { registered: true, created_at: EARLIER, rotated_at: null, digits: 8, period_seconds: 30 },
        breakglassError: "That phone has not set up an offline code yet, so there is nothing to derive. Try again after it checks in.",
        installedApps,
        capabilities,
        required: [],
      }),
    ),
  },
  {
    source: "breakglassPage",
    name: "parent code",
    html: frame(
      views.breakglassPage({
        device,
        family,
        csrf,
        scope: "dns_pause_15m",
        code: "29611199",
        digits: 8,
        expiresAt: new Date(Date.parse(NOW) + 30_000).toISOString(),
      }),
      { current: "overview" },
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
    source: "reportsPage",
    name: "reports with summaries and alerts",
    html: frame(
      views.reportsPage({
        family,
        devices: [device],
        totals: new Map([["dev1", { "2026-12-05": 9000 }]]),
        dates: ["2026-12-04", "2026-12-05", "2026-12-06"],
        days: 7,
        email,
        csrf,
        // One of each completeness word, a provisional day, and both evidence kinds, so
        // the audit sees every shape the page can put on screen at once.
        summaries: new Map([
          [
            "dev1",
            {
              days: [
                { local_date: "2026-12-04", total_foreground_seconds: 1800, completeness: "complete", top_apps: [{ package: "com.android.chrome", seconds: 1800 }] },
                { local_date: "2026-12-05", total_foreground_seconds: 9000, completeness: "partial", top_apps: [{ package: "com.android.chrome", seconds: 9000 }] },
                { local_date: "2026-12-06", total_foreground_seconds: 0, completeness: "degraded", top_apps: [] },
                { local_date: "2026-12-07", total_foreground_seconds: 600, completeness: "partial", provisional: true, top_apps: [] },
              ],
            },
          ],
        ]),
        alerts: [
          {
            id: "alert-spike",
            device_id: "dev1",
            kind: "USAGE_SPIKE",
            severity: "warning",
            state: "open",
            created_at: EARLIER,
            evidence: { local_date: "2026-12-05", day_seconds: 9000, baseline_seconds: 750, days_compared: 2 },
            evidence_refs: [
              { type: "daily_summary", id: "s1", local_date: "2026-12-05" },
              { type: "device_event", id: "e1", observed_at: EARLIER },
              { type: "unknown_row", id: "u1" },
            ],
          },
          {
            id: "alert-burst",
            device_id: "dev1",
            kind: "GUARD_DISABLED_BURST",
            severity: "critical",
            state: "acknowledged",
            created_at: NOW,
            acknowledged_at: NOW,
            evidence: { event_count: 3, threshold: 3, first_at: EARLIER, last_at: NOW },
            evidence_refs: [{ type: "device_event", id: "e2", observed_at: NOW }],
          },
        ],
        closedAlerts: [
          {
            id: "alert-closed",
            device_id: "dev1",
            kind: "DEVICE_SILENT",
            state: "resolved",
            resolved_at: NOW,
            evidence: {},
            evidence_refs: [],
          },
        ],
        contexts: new Map([
          [
            "dev1",
            {
              available: true,
              captured_at: NOW,
              fields: {
                battery_pct: { state: "ok", value: 72 },
                is_charging: { state: "ok", value: true },
                network_type: { state: "ok", value: "wifi" },
                dnd_mode: { state: "permission_denied" },
                sensors: { state: "unavailable" },
              },
            },
          ],
        ]),
      }),
    ),
  },
  {
    source: "statsPage",
    name: "stats",
    html: frame(views.statsPage({ device, stats, family, email, days: 7, screenTime })),
  },
  {
    source: "callsPage",
    name: "call log",
    html: frame(views.callsPage({
      device,
      family,
      total: 2,
      rows: [
        { id: "call1", observed_at: NOW, call_type: "incoming", number: "peer:abc", duration_seconds: 125 },
        { id: "call2", observed_at: EARLIER, call_type: "missed", number: "[redacted]", duration_seconds: 0 },
      ],
    })),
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
    // KB-FILTER-01: the diary with a type filter running — the Calls chip is the
    // active one (aria-current + the active class), a Clear filter pill appears,
    // and the timeline holds only the filtered rows. The filtered state draws
    // controls the unfiltered page never shows, so it is audited on its own.
    source: "diaryPage",
    name: "diary filtered to calls",
    html: frame(
      views.diaryPage({
        ...common,
        entries: [],
        activity: activity.filter((row) => row.event_type === "CALL_LOG"),
        type: "calls",
      }),
    ),
  },
  {
    // The filter can also be active with nothing to show for it: the chips and
    // the Clear link stand around an empty timeline, which is its own layout.
    source: "diaryPage",
    name: "diary filtered to snapshots, empty",
    html: frame(
      views.diaryPage({
        ...common,
        entries: [],
        activity: [],
        type: "snapshot",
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
              title: "Parent",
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
    source: null,
    name: "screen snapshot in English",
    html: screenSnapshotRender("en"),
  },
  {
    source: null,
    name: "screen snapshot in Spanish",
    html: screenSnapshotRender("es"),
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
    source: "provisionPage",
    name: "zero-touch: the form that makes a square",
    html: frame(views.provisionPage({ csrf, familyId: family.id, devices: [device] })),
  },
  {
    source: "provisionPage",
    name: "zero-touch: the square itself",
    html: frame(
      views.provisionPage({
        csrf,
        familyId: family.id,
        devices: [device],
        token: "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q",
        tokenId: "11111111-2222-3333-4444-555555555555",
        expiresAt: NOW,
        qr: provisionQr,
        nickname: "Casey's phone",
      }),
    ),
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
  // The owner's own page, and the state a deletion leaves it in. Both are branches a
  // parent meets exactly once, so the audit has to see them before then.
  {
    source: "overviewPage",
    name: "overview, owner",
    html: frame(
      views.overviewPage({
        devices: [device],
        usage: { dev1: { seconds: 3600, basis: "today", paired_at: "2026-12-01T12:00:00Z" } },
        family,
        email,
        csrf,
        isOwner: true,
        home: null,
        homeStatus: { devices: [] },
        newestFix: null,
      }),
    ),
  },
  {
    source: "overviewPage",
    name: "overview, deletion scheduled",
    html: frame(
      views.overviewPage({
        devices: [],
        usage: {},
        family: { ...family, deletion_state: "pending_deletion" },
        email,
        csrf,
        familyState: "pending_deletion",
        isOwner: true,
        deletion: { job_state: "queued", receipt_code: "a".repeat(64) },
        home: null,
        homeStatus: { devices: [] },
        newestFix: null,
      }),
    ),
  },
  {
    source: "deletionReceiptPage",
    name: "deletion receipt",
    html: frame(
      views.deletionReceiptPage({
        code: "e".repeat(64),
        receipt: {
          receipt: {
            v: 1,
            kind: "family_deletion_receipt",
            family_fingerprint: "a".repeat(64),
            requested_at: EARLIER,
            completed_at: NOW,
            counts: { devices: 1, device_events: 42, archived_device_events: 3, audit_log: 9 },
            audit: { entries: 9, head: "b".repeat(64), broken: 0 },
            key_id: "host-hmac-sha256-v1",
          },
          signature: "c".repeat(64),
          payload_sha256: "d".repeat(64),
          key_id: "host-hmac-sha256-v1",
          schema_version: 1,
          valid: true,
          reason: null,
        },
      }),
      { familyId: "" },
    ),
  },
  {
    source: "householdPage",
    name: "household",
    html: frame(
      views.householdPage({
        family,
        role: "owner",
        csrf,
        members: [
          { user_id: "u1", display_name: "Ada Owner", role: "owner", status: "active", is_self: true, expires_at: null },
          { user_id: "u2", display_name: "Pat Parent", role: "parent", status: "active", is_self: false, expires_at: NOW },
          { user_id: "u3", display_name: "Vic Viewer", role: "viewer", status: "active", is_self: false, expires_at: null },
        ],
        children: [
          {
            profile_id: "c1",
            name: "Robin",
            timezone: "America/Los_Angeles",
            local_date: "2026-12-06",
            offline_grace_margin_seconds: 600,
            budget_seconds: 5400,
            used_seconds: 3600,
            remaining_seconds: 1800,
            overshoot_seconds: 600,
            split_brain: true,
            apps: [
              { package: "com.example.chat", budget_seconds: 1800, used_seconds: 2400, remaining_seconds: 0, overshoot_seconds: 600 },
              { package: "com.android.chrome", budget_seconds: 3600, used_seconds: 1200, remaining_seconds: 2400, overshoot_seconds: 0 },
            ],
            devices: [
              { id: "dev1", nickname: "Robin's phone", last_seen_at: NOW, stale: false },
              { id: "dev2", nickname: "Robin's tablet", last_seen_at: EARLIER, stale: true },
            ],
          },
        ],
        devices: [device, secondDevice],
      }),
      { current: "household" },
    ),
  },
  {
    source: "householdPage",
    name: "household as a viewer",
    html: frame(
      views.householdPage({
        family,
        role: "viewer",
        csrf,
        members: [
          { user_id: "u1", display_name: "Ada Owner", role: "owner", status: "active", is_self: false, expires_at: null },
          { user_id: "u3", display_name: "Vic Viewer", role: "viewer", status: "active", is_self: true, expires_at: NOW },
        ],
        children: [],
        devices: [],
      }),
      { current: "household" },
    ),
  },
  {
    source: "policyMergePage",
    name: "policy merge",
    html: frame(
      views.policyMergePage({
        device,
        family,
        csrf,
        baseRevision: 4,
        theirsRevision: 5,
        mineJson: JSON.stringify(policyBody),
        conflicts: [
          { path: ["rules", "apps", "com.example.chat"], base: { package: "com.example.chat", daily_budget_seconds: 900 }, theirs: { package: "com.example.chat", daily_budget_seconds: 1800 }, mine: { package: "com.example.chat", daily_budget_seconds: 1200 } },
          { path: ["rules", "capture", "screen_text_seconds"], base: 30, theirs: 60, mine: 45 },
          { path: ["rules", "apps", "com.example.game"], base: { package: "com.example.game", daily_budget_seconds: 1800 }, theirs: undefined, mine: { package: "com.example.game", daily_budget_seconds: 2400 } },
        ],
      }),
      { current: "overview" },
    ),
  },
  {
    source: "custodyPage",
    name: "custody keys, latched household",
    html: frame(
      views.custodyPage({
        family,
        csrf,
        rpId: "portal.example.test",
        stepUpSecondsLeft: 240,
        listing: {
          split_custody_latched: true,
          isOwner: true,
          keys: [
            {
              parent_key_id: "a".repeat(64),
              scheme: "webauthn_es256",
              label: "Ada's YubiKey",
              status: "active",
              user_id: "u1",
              holder: "Ada Owner",
              mine: true,
              created_at: NOW,
            },
            {
              parent_key_id: "b".repeat(64),
              scheme: "ed25519",
              label: null,
              status: "active",
              user_id: "u2",
              holder: "Ben Parent",
              mine: false,
              created_at: EARLIER,
            },
            {
              parent_key_id: "c".repeat(64),
              scheme: "ed25519",
              label: "Old card",
              status: "retired",
              user_id: "u2",
              holder: "Ben Parent",
              mine: false,
              created_at: EARLIER,
            },
          ],
        },
        standing: {
          active: 2,
          holders: 2,
          latched: true,
          ready: true,
          missingKeys: 0,
          missingHolders: 0,
          myKeys: [{ parent_key_id: "a".repeat(64) }],
        },
      }),
      { current: "custody" },
    ),
  },
  {
    source: "custodyPage",
    name: "custody keys, first key",
    html: frame(
      views.custodyPage({
        family,
        csrf,
        rpId: "portal.example.test",
        listing: { split_custody_latched: false, isOwner: false, keys: [] },
        standing: {
          active: 0,
          holders: 0,
          latched: false,
          ready: false,
          missingKeys: 2,
          missingHolders: 2,
          myKeys: [],
        },
        error: "That key was not registered. Nothing changed.",
      }),
      { current: "custody" },
    ),
  },
  {
    source: "coSignPage",
    name: "co-sign a deletion with a hardware key",
    html: frame(
      views.coSignPage({
        family,
        csrf,
        action: "delete_family",
        title: "Co-sign the deletion",
        summary: "Deleting this household needs the other parent's key as well as the request.",
        challengeId: "11111111-2222-4333-8444-555555555555",
        challenge: "A".repeat(43),
        sha256: "d".repeat(64),
        offline: JSON.stringify({ action: "delete_family", family_id: family.id, nonce: "x" }),
        keys: [{ parent_key_id: "a".repeat(64), scheme: "ed25519", label: "Kitchen card", holder: "Ada Owner" }],
        returnPath: `/f/${family.id}`,
        intent: { pd_challenge: "A".repeat(43) },
      }),
      { current: "overview" },
    ),
  },
  {
    source: "coSignPage",
    name: "co-sign a policy that could not be prepared",
    html: frame(
      views.coSignPage({
        family,
        csrf,
        action: "publish_policy",
        title: "Cannot co-sign yet",
        summary: "Nothing to prepare.",
        challenge: "",
        sha256: "",
        offline: "",
        keys: [],
        returnPath: `/f/${family.id}`,
        intent: {},
        error: "There is nothing to co-sign yet. Request the action first, then come back to this page.",
      }),
      { current: "overview" },
    ),
  },
  {
    source: "updatesPage",
    name: "update approval with a candidate",
    html: frame(
      views.updatesPage({
        family,
        device,
        email,
        csrf,
        gate: null,
        candidate: {
          versionCode: 2026121301,
          versionName: "0.29.0",
          sha256: "ab".repeat(32),
          signerDigests: ["4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723"],
          size: 41852911,
          fileName: "com.jeffers.phonediary_2026121301.apk",
        },
        repository: { ok: true },
        policyBody: { rules: { apps: [] }, device_owner: { auto_update: { enabled: true } } },
        latched: true,
        canApprove: true,
        policyRevision: 4,
      }),
    ),
  },
  {
    source: "updatesPage",
    name: "update approval already pinned",
    html: frame(
      views.updatesPage({
        family,
        device,
        email,
        csrf,
        gate: {
          mode: "parent_pinned",
          allowed_apk_sha256: "ab".repeat(32),
          allowed_version_code: 2026121301,
          allowed_signer_sha256: "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723",
          git_tag: "v0.29.0",
          rekor_log_index: 148291044,
          expires_at: "2026-12-21T16:00:00Z",
        },
        candidate: {
          versionCode: 2026121301,
          versionName: "0.29.0",
          sha256: "ab".repeat(32),
          signerDigests: ["4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723"],
          size: 41852911,
          fileName: "com.jeffers.phonediary_2026121301.apk",
        },
        repository: { ok: true },
        policyBody: { rules: { apps: [] }, device_owner: { auto_update: { enabled: true } } },
        latched: false,
        canApprove: true,
        policyRevision: 5,
      }),
    ),
  },
  {
    source: "integrityPage",
    name: "proof and integrity",
    html: frame(views.integrityPage({ family, role: "viewer", bundle: verificationBundle }), { current: "integrity" }),
  },
  {
    // The 403 a viewer gets. It is its own page, not a variant of the error page: the
    // sentence names the record that was refused, and the audit should cover it.
    source: "accessDeniedPage",
    name: "access denied (viewer)",
    html: frame(
      views.accessDeniedPage({
        reason: "diary",
        backHref: `/f/${family.id}/devices/${device.id}`,
        backLabel: "Back to this phone",
      }),
      { current: "diary" },
    ),
  },
  {
    // The SMS surface KB-SMS-01 shipped RPCs for and the portal did not render: the
    // thread list and one conversation. Both are owner/parent pages, so they are audited
    // as pages, not fragments.
    source: "smsThreadsPage",
    name: "SMS threads",
    html: frame(
      views.smsThreadsPage({
        device,
        family,
        email,
        csrf,
        rows: [
          {
            peer_address: "+155****0002",
            message_count: 1,
            last_direction: "incoming",
            last_observed_at: NOW,
            last_snippet: "Other thread here",
          },
          {
            peer_address: "+155****0001",
            message_count: 2,
            last_direction: "outgoing",
            last_observed_at: EARLIER,
            last_snippet: null,
          },
        ],
        page: 1,
        hasNext: false,
        nextHref: "",
      }),
      { current: "sms" },
    ),
  },
    {
    name: "filesPage (populated)",
    source: "filesPage",
    html: frame(
      views.filesPage({
        device,
        family,
        results: [
          {
            path: "Documents",
            relative_path: "Documents",
            file_name: "Documents",
            directory: "",
            size_bytes: null,
            mime_type: null,
            modified_at: "2026-12-19T18:00:00Z",
            is_directory: true,
          },
          {
            path: "Documents/paper.pdf",
            relative_path: "Documents/paper.pdf",
            file_name: "paper.pdf",
            directory: "Documents",
            size_bytes: 2048,
            mime_type: "application/pdf",
            modified_at: "2026-12-19T18:00:00Z",
            is_directory: false,
          },
        ],
        query: { path: "Documents", limit: 50, offset: 0, page: 1 },
        hasMore: false,
      }),
      { title: "Files", familyId: family.id, current: "files" },
    ),
  },
  {
    source: "smsMessagesPage",
    name: "SMS messages",
    html: frame(
      views.smsMessagesPage({
        device,
        family,
        email,
        csrf,
        peer: "+155****0001",
        rows: [
          { id: "11111111-2222-4333-8444-555555555555", direction: "incoming", observed_at: NOW, body: "Dinner at seven", metadata_only: false },
          { id: "99999999-8888-7777-6666-555555555555", direction: "outgoing", observed_at: EARLIER, body: null, metadata_only: true },
        ],
        page: 1,
        hasNext: false,
        nextHref: "",
        backHref: `/f/${family.id}/devices/${device.id}/sms`,
      }),
      { current: "sms" },
    ),
  },
  {
    // F-005: a search result for a call and for a text. The rows are shaped like the
    // RPC's answer — no payload, only the fields it returns — so the renderer has to
    // name them and say something useful without inventing a snippet.
    source: null,
    name: "diary search with a call and a text",
    html: frame(
      views.diaryPage({
        device,
        family,
        email,
        csrf,
        entries: [],
        activity: [],
        week: [],
        page: 1,
        timeZone: "America/Los_Angeles",
        search: {
          q: "type:CALL_LOG",
          results: [
            {
              event_id: "11111111-2222-4333-8444-555555555555",
              event_type: "CALL_LOG",
              observed_at: NOW,
              package: null,
              label: null,
              title: null,
              channel: null,
              snippet: null,
            },
            {
              event_id: "99999999-8888-7777-6666-555555555555",
              event_type: "SMS_MESSAGE",
              observed_at: EARLIER,
              package: null,
              label: null,
              title: null,
              channel: null,
              snippet: null,
            },
          ],
          total: 2,
          described: "type call_log",
          unknown: [],
          mode: "all",
          degraded: false,
          page: 1,
          pageSize: 25,
          filters: [],
          recovery: [],
        },
      }),
      { current: "diary" },
    ),
  },
  {
    name: "docs-index",
    source: "docsIndexPage",
    html: views.layout({
      title: "Phone Diary user guides",
      current: "docs",
      body: views.docsIndexPage({ signedIn: false }),
    }),
  },
  {
    name: "docs-getting-started",
    source: "docsGettingStartedPage",
    html: views.layout({
      title: "Getting started",
      current: "docs",
      body: views.docsGettingStartedPage({ signedIn: false }),
    }),
  },
  {
    name: "docs-provisioning-guest",
    source: "docsProvisioningPage",
    html: views.layout({
      title: "Device Owner provisioning",
      current: "docs",
      body: views.docsProvisioningPage({ signedIn: false }),
    }),
  },
  {
    name: "docs-provisioning-signed-in",
    source: "docsProvisioningPage",
    html: views.layout({
      title: "Device Owner provisioning",
      email,
      current: "docs",
      body: views.docsProvisioningPage({
        signedIn: true,
        csrf,
        families: [family],
        form: {
          downloadUrl: "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_1.apk",
          signatureChecksum: "T3vcIJLEhW_sRl-XOv5wP76kdzYojgiH5QpAuNdyIxA",
          nickname: "Pixel 7a",
          portalUrl: "https://portal.example.test",
          supabaseUrl: "https://supabase.example.test",
        },
        qrSvg: provisioningQrSvg(
          zeroTouchPayload({
            portalUrl: "https://portal.example.test",
            supabaseUrl: "https://supabase.example.test",
            token: "A".repeat(43),
            nickname: "Pixel 7a",
            downloadUrl: "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_1.apk",
            signerChecksum: "T3vcIJLEhW_sRl-XOv5wP76kdzYojgiH5QpAuNdyIxA",
          }),
        ),
        payloadJson: "{}",
        byteLength: 2,
      }),
    }),
  },
  {
    name: "docs-privacy",
    source: "docsPrivacyPage",
    html: views.layout({
      title: "Privacy, transparency & retention",
      current: "docs",
      body: views.docsPrivacyPage({ signedIn: false }),
    }),
  },
  {
    name: "docs-changelogs",
    source: "docsChangelogsPage",
    html: views.layout({
      title: "Release changelogs",
      current: "docs",
      body: views.docsChangelogsPage({
        githubEntries: [
          {
            tag: "v0.64.0",
            name: "v0.64.0",
            publishedAt: "2026-12-30",
            url: "https://github.com/freyajeffers/phone-diary/releases/tag/v0.64.0",
            body: "Initial release notes.",
          },
        ],
        fdroidEntries: [
          {
            versionName: "0.64.0",
            versionCode: 2026123001,
            addedAt: "2026-12-30",
            whatsNew: "F-Droid build release notes.",
            downloadUrl: "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_2026123001.apk",
            sha256: "a".repeat(64),
          },
        ],
      }),
    }),
  },
  {
    name: "setup-step-1",
    source: "setupWizardPage",
    html: views.layout({
      title: `Setup · ${device.nickname}`,
      email,
      familyId: family.id,
      body: views.setupWizardPage({
        device,
        family,
        csrf,
        step: 1,
        managed: true,
        expectedRevision: 0,
        draft: { trustLevel: "balanced", bedtimeStart: "21:30", bedtimeEnd: "07:00", apps: [] },
      }),
    }),
  },
  {
    name: "setup-step-2-apps",
    source: "setupWizardPage",
    html: views.layout({
      title: `Setup · ${device.nickname}`,
      email,
      familyId: family.id,
      body: views.setupWizardPage({
        device,
        family,
        csrf,
        step: 2,
        managed: true,
        expectedRevision: 0,
        draft: {
          trustLevel: "balanced",
          bedtimeStart: "21:30",
          bedtimeEnd: "07:00",
          apps: [
            { package: "com.android.chrome", label: "Chrome", key: "com_android_chrome", preset: "60", exact: "", minutes: 60 },
            { package: "com.example.game", label: "Blocks", key: "com_example_game", preset: "30", exact: "", minutes: 30 },
          ],
        },
      }),
    }),
  },
  {
    name: "setup-step-2-empty",
    source: "setupWizardPage",
    html: views.layout({
      title: `Setup · ${device.nickname}`,
      email,
      familyId: family.id,
      body: views.setupWizardPage({
        device,
        family,
        csrf,
        step: 2,
        managed: true,
        expectedRevision: 0,
        draft: { trustLevel: "guided", bedtimeStart: "20:30", bedtimeEnd: "07:00", apps: [] },
      }),
    }),
  },
  {
    name: "setup-step-3",
    source: "setupWizardPage",
    html: views.layout({
      title: `Setup · ${device.nickname}`,
      email,
      familyId: family.id,
      body: views.setupWizardPage({
        device,
        family,
        csrf,
        step: 3,
        managed: true,
        expectedRevision: 0,
        draft: {
          trustLevel: "balanced",
          bedtimeStart: "21:30",
          bedtimeEnd: "07:00",
          apps: [
            { package: "com.android.chrome", label: "Chrome", key: "com_android_chrome", preset: "60", exact: "", minutes: 60 },
          ],
        },
        changes: [
          { path: "rules.trust_level", sentence: "Trust level is set to “Balanced” — Limits stay, but the phone stops treating the child as a suspect." },
          { path: "device_owner.quarantine_enabled", sentence: "Newly installed apps wait for a parent's approval before they can open." },
          { path: "device_owner.bedtime", sentence: "Bedtime runs from 21:30 to 07:00." },
          { path: "rules.apps.com.android.chrome", sentence: "Chrome (com.android.chrome): 60 minutes per day." },
        ],
        lint: [],
      }),
    }),
  },
];
