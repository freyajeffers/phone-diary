// @ts-check
// W01-04 Stream B: the controls a parent uses, and what they announce.
//
// Four things this file exists for, each of which was a real defect:
//
//   * a pause had one length — an hour — and no way to ask for another (`T24`);
//   * a refusal and a confirmation were rendered in the same green panel, so "that did
//     not save" read like a success, and a `.title` tooltip was the only explanation of
//     the one pill whose words are not self-evident (`T25`, `T30`);
//   * `/theme` threw the parent back to `/` because the header links carry no `back`, and
//     the obvious repair — trusting `Referer` — is an open redirect if it is not
//     validated (`T27`);
//   * every mutating form answers an expired token with a 400 page (or a silent bounce),
//     so a stale tab lost the page it was working on (`T37`).
//
// `index.js` starts a server at import time and cannot be imported by a test, so the
// route shapes are pinned as source contracts here; the live behaviour — a real 303, a
// real Set-Cookie, a page that says nothing was changed — is covered by e2e.sh.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import {
  DEFAULT_OVERRIDE_MINUTES,
  DEFAULT_PAUSE_MINUTES,
  MAX_OVERRIDE_MINUTES,
  PAUSE_PRESETS,
  RESTORE_CODE_COOKIE,
  SESSION_EXPIRED,
  commandPayload,
  commandTtlSeconds,
  formErrorPath,
  overrideMinutes,
  pauseMinutes,
  pauseTtlSeconds,
  sameOriginRefererPath,
  sameSitePath,
  themeBackTarget,
} from "../src/lib/portal-controls.js";
import { formErrorTarget } from "../src/lib/csrf.js";
import {
  advancedPolicyPage,
  deviceControlsPage,
  devicePage,
  formErrorSentence,
  invitePanel,
  overviewPage,
  requestsPage,
} from "../src/views.js";
import { bundle, route as routeSource } from "./source-bundle.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const source = bundle();

/**
 * Escapes every regex metacharacter, not just the one the caller happened to
 * think about. Interpolating a label into a pattern with a partial escape is
 * how a literal `(`, `[` or `+` in copy turns into a pattern that matches
 * something else entirely.
 *
 * @param {string} text
 * @returns {string}
 */
function escapeRegExp(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

const BASE = "https://portal.example.org";
const family = { id: "f1", name: "Household" };
const device = {
  id: "d1",
  nickname: "Maddie phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: "2026-12-05T12:00:00.000Z",
};
const revision = {
  revision: 1,
  body: { rules: { apps: [{ package: "org.lineageos.jelly", daily_budget_seconds: 600 }] } },
  published_at: "2026-12-05T11:00:00.000Z",
  signing_key_id: "local-dev-1",
};

const overview = (overrides = {}) =>
  overviewPage({
    devices: [device],
    usage: { d1: { seconds: 0, basis: "today" } },
    topByDevice: { d1: [] },
    family,
    email: "parent@example.com",
    csrf: "csrf",
    ...overrides,
  });

const devicePageOf = (overrides = {}) =>
  devicePage({
    device,
    policy: { id: "p1", current_revision: 1, status: "active" },
    revision,
    usageRows: [],
    commands: [],
    family,
    email: "parent@example.com",
    csrf: "csrf",
    capabilities: [],
    required: [],
    ...overrides,
  });

/** The text of one route handler, from its registration to the closing `});`. */
/** @param {string} marker */
function route(marker) {
  const match = /^app\.(get|post)\("([^"]+)"/.exec(marker);
  assert.ok(match, `${marker} should name a route`);
  return routeSource(match[2], match[1]);
}

/**
 * Every `type="number"` input in a rendered page, so one can be checked for the
 * keyboard hint rather than the file being grepped for it.
 * @param {string} html
 */
function numberInputs(html) {
  return [...html.matchAll(/<input\b[^>]*type="number"[^>]*>/g)].map((m) => m[0]);
}

/**
 * Every CSRF branch in the route modules, as `{line, body}`.
 *
 * The double-submit check is one idiom repeated per route; T37 is the rule that each of
 * them answers with a redirect to the page it came from, so the contract is checked
 * against the idiom rather than against a remembered list of routes.
 */
function csrfBranches() {
  const needle = 'if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {';
  const branches = [];
  let from = 0;
  for (;;) {
    const start = source.indexOf(needle, from);
    if (start < 0) return branches;
    const end = source.indexOf("\n  }\n", start);
    assert.ok(end > start, "a CSRF branch should close");
    branches.push({ line: source.slice(0, start).split("\n").length, body: source.slice(start, end + 4) });
    from = end;
  }
}

// ---------------------------------------------------------------------------
// T24 — timed pause presets
// ---------------------------------------------------------------------------

test("a pause is one of four lengths, picked rather than typed", () => {
  assert.deepEqual(
    PAUSE_PRESETS.map((p) => [p.value, p.label]),
    [
      ["15", "15 minutes"],
      ["30", "30 minutes"],
      ["60", "1 hour"],
      ["1440", "Until tomorrow (24 hours)"],
    ],
  );
  // The default is the phone's own fallback, so a bare `kind=pause` from an old form or a
  // bookmark still means what it always meant.
  assert.equal(DEFAULT_PAUSE_MINUTES, 60);
});

test("a preset becomes the TTL the phone turns into the end of the pause", () => {
  // `CommandApplier.applyPause` pauses until the command's own `expires_at`, so this
  // conversion is the pause. One place, and these numbers.
  assert.equal(pauseTtlSeconds("15"), 15 * 60);
  assert.equal(pauseTtlSeconds("30"), 30 * 60);
  assert.equal(pauseTtlSeconds("60"), 3600);
  assert.equal(pauseTtlSeconds("1440"), 86400);
});

test("a pause the backend would refuse is clamped, not sent to fail", () => {
  // rpc_issue_command_v1 accepts 60..86400 seconds.
  assert.equal(pauseTtlSeconds("0"), 3600, "zero is not a pause; the default is");
  assert.equal(pauseTtlSeconds("-30"), 3600);
  assert.equal(pauseTtlSeconds("999999"), 86400, "a day is the ceiling, not an error");
  assert.equal(pauseTtlSeconds("nonsense"), 3600);
  assert.equal(pauseTtlSeconds(""), 3600);
  assert.equal(pauseTtlSeconds(undefined), 3600);
  // A fractional or numeric form value is still a pause, rounded to a minute.
  assert.equal(pauseMinutes("14.6"), 15);
  assert.equal(pauseMinutes(1440), 1440);
});

test("a command's body carries only the fields its kind reads", () => {
  // A pause has no body: the phone ends it at the command's own `expires_at`, so a
  // `minutes` field here would be a promise nothing on the phone reads.
  assert.deepEqual(commandPayload("pause", { minutes: 60 }), {});
  assert.deepEqual(commandPayload("resume"), {});
  assert.deepEqual(commandPayload("bonus_time", { minutes: 15 }), { minutes: 15 });
  assert.deepEqual(
    commandPayload("override_allow", { overridePackage: "com.example.reader", overrideMinutes: 90 }),
    { package: "com.example.reader", minutes: 90 },
  );
  // Lost mode is two directions of one switch, and the parent's contact is never in the
  // body: the phone reads it from the signed policy.
  assert.deepEqual(commandPayload("lost_mode", { lost: true }), { enabled: true });
  assert.deepEqual(commandPayload("lost_mode", { lost: false }), { enabled: false });
  assert.deepEqual(commandPayload("lost_mode", {}), { enabled: false });
});

test("a command lives exactly as long as it means to", () => {
  assert.equal(commandTtlSeconds("pause", { pauseSeconds: 1800 }), 1800, "the TTL is the pause");
  assert.equal(commandTtlSeconds("unenroll_device_owner", { unenrollSeconds: 900 }), 900);
  // An override's lifetime and its payload minutes are the same number.
  assert.equal(commandTtlSeconds("override_allow", { overrideMinutes: 90 }), 90 * 60);
  assert.equal(commandTtlSeconds("override_allow", { overrideMinutes: 99999 }), 86400);
  // Everything else uses the backend's default hour.
  assert.equal(commandTtlSeconds("lost_mode"), 3600);
  assert.equal(commandTtlSeconds("bonus_time"), 3600);
  assert.equal(commandTtlSeconds("check_update"), 3600);
});

test("an override length is clamped to the window the family can offer", () => {
  assert.equal(DEFAULT_OVERRIDE_MINUTES, 60);
  assert.equal(MAX_OVERRIDE_MINUTES, 1440);
  assert.equal(overrideMinutes("90"), 90);
  assert.equal(overrideMinutes(15), 15);
  assert.equal(overrideMinutes(""), DEFAULT_OVERRIDE_MINUTES);
  assert.equal(overrideMinutes(undefined), DEFAULT_OVERRIDE_MINUTES);
  assert.equal(overrideMinutes("nonsense"), DEFAULT_OVERRIDE_MINUTES);
  assert.equal(overrideMinutes("0"), DEFAULT_OVERRIDE_MINUTES, "no window is not a window");
  assert.equal(overrideMinutes("999999"), MAX_OVERRIDE_MINUTES, "a day is the ceiling");
});

test("the device page offers the presets with no JavaScript", () => {
  const html = deviceControlsPage({
    device: { id: "d1", family_id: "f1", nickname: "Sam's phone", model: "Pixel", policy_state: "active" },
    policy: { current_revision: 1 },
    revision: null,
    commands: [],
    family: { id: "f1", name: "Household" },
    csrf: "csrf",
  });
  // A row of chips over a radio group rather than a select: on a phone the native picker
  // is a second screen for four words, and a radio is still one form value.
  assert.match(html, /<fieldset class="chips" id="pause_minutes">/);
  for (const preset of PAUSE_PRESETS) {
    assert.match(html, new RegExp(`<input type="radio" name="pause_minutes" value="${preset.value}"`));
    assert.match(html, new RegExp(`>${preset.short}</span>`), `${preset.value} has no chip label`);
    // The visible word is short; the accessible name still says the whole duration.
    assert.match(html, new RegExp(`— ${escapeRegExp(preset.label)}</span>`));
  }
  assert.match(html, /name="pause_minutes" value="60" checked/, "the form starts on an hour");
  // The command kind travels in the form rather than in a select that has to mean two
  // different things depending on which option is chosen.
  assert.match(html, /<input type="hidden" name="kind" value="pause">/);
  assert.match(html, /<input type="hidden" name="kind" value="resume">/);
  assert.match(html, /<button type="submit"[^>]*>Pause the phone<\/button>/);
  assert.match(html, /<button type="submit"[^>]*>Resume now<\/button>/);
});

test("a pause is sent as a TTL, because a payload field the phone ignores would lie", () => {
  const commands = route('app.post("/f/:familyId/devices/:deviceId/commands"');
  assert.match(commands, /pauseTtlSeconds\(formValue\(c, "pause_minutes"\) \|\| formValue\(c, "minutes"\)\)/);
  // The lifetime and the body are built together from one input, so the TTL a pause
  // carries cannot drift from what the phone ends the pause by.
  assert.match(commands, /p_ttl_seconds:[\s\S]{0,160}commandTtlSeconds\(kind,/);
  assert.match(commands, /pauseSeconds,/);
  // A day override is the one command whose length it decides for itself: it is a
  // calendar day on the phone, not a number the page typed.
  assert.match(commands, /p_ttl_seconds: dayOverride[\s\S]{0,80}DAY_OVERRIDE_TTL_SECONDS/);
  assert.doesNotMatch(
    commands,
    /kind === "pause" \? \{ minutes/,
    "the device reads the pause end, not a minutes field",
  );
});

// ---------------------------------------------------------------------------
// T25 — an error is an alert, a confirmation is a status
// ---------------------------------------------------------------------------

test("a home that failed to save is announced as an error, not a success", () => {
  const failed = overview({ notice: "home-failed" });
  assert.match(failed, /<div class="notice bad" role="alert">That did not save/);
  const expired = overview({ notice: "home-expired" });
  assert.match(expired, /<div class="notice bad" role="alert">/);

  const saved = overview({ notice: "home-set" });
  assert.match(saved, /role="status"/);
  assert.doesNotMatch(saved, /role="alert"/, "nothing went wrong");
});

test("a revision the phone accepted is a status; one it refused is an alert", () => {
  const accepted = devicePageOf({
    ack: { revision: 4, result: "applied", acknowledged_at: "2026-12-05T11:59:00.000Z" },
  });
  assert.match(accepted, /<p class="meta" role="status">This phone accepted revision 4/);
  assert.doesNotMatch(accepted, /role="alert"/);

  const refused = devicePageOf({
    ack: { revision: 4, result: "rejected", reason_code: "malformed_payload" },
  });
  assert.match(refused, /<div class="notice bad" role="alert">/);
  assert.match(refused, /This phone refused revision 4/);
});

test("an expired form says what happened, in the error voice, on the page it came from", () => {
  const sentence = formErrorSentence(SESSION_EXPIRED);
  assert.match(sentence, /nothing was changed/i);
  assert.equal(formErrorSentence("csrf"), sentence, "the old key keeps working");
  assert.equal(formErrorSentence("constructor"), "", "look keys up, never inherit them");
  assert.equal(formErrorSentence(undefined), "");

  const page = overview({ error: sentence });
  assert.match(page, /<div class="notice bad" role="alert">That form expired, so nothing was changed/);

  const requests = requestsPage({
    family,
    commands: [],
    devices: [device],
    email: "parent@example.com",
    csrf: "csrf",
    error: sentence,
  });
  assert.match(requests, /<div class="notice bad" role="alert">/);
});

// ---------------------------------------------------------------------------
// T27 — a validated same-origin referer on /theme
// ---------------------------------------------------------------------------

test("a theme switch returns to the page it was pressed on", () => {
  assert.equal(
    themeBackTarget({ referer: `${BASE}/f/f1/devices/d1?tab=usage`, baseUrl: BASE }),
    "/f/f1/devices/d1?tab=usage",
  );
  assert.equal(
    themeBackTarget({ referer: `${BASE}/f/f1`, baseUrl: `${BASE}/` }),
    "/f/f1",
    "a trailing slash on the configured base is not a different origin",
  );
});

test("a referer from anywhere else is refused", () => {
  for (const referer of [
    "https://evil.example/f/f1",
    "https://portal.example.org.evil.test/f/f1",
    "http://portal.example.org/f/f1",
    "javascript:alert(1)",
    "http://[::1",
    "",
  ]) {
    assert.equal(themeBackTarget({ referer, baseUrl: BASE }), "/", referer);
    assert.equal(sameOriginRefererPath(referer, BASE), "", referer);
  }
});

test("an explicit back still wins, and is held to the same rule", () => {
  assert.equal(themeBackTarget({ back: "/demo", baseUrl: BASE }), "/demo");
  assert.equal(
    themeBackTarget({ back: "//evil.example", referer: `${BASE}/f/f1`, baseUrl: BASE }),
    "/f/f1",
    "a rejected back falls back to the validated referer, not to the attacker",
  );
  assert.equal(themeBackTarget({ back: "//evil.example", baseUrl: BASE }), "/");
  assert.equal(themeBackTarget({ back: "/\\evil.example", baseUrl: BASE }), "/");
});

test("a referer on the theme route cannot bounce a switch into a switch", () => {
  assert.equal(themeBackTarget({ referer: `${BASE}/theme?set=dark`, baseUrl: BASE }), "/");
});

test("sameSitePath accepts this portal's paths and nothing that leaves it", () => {
  assert.equal(sameSitePath("/f/f1?x=1"), "/f/f1?x=1");
  assert.equal(sameSitePath("/"), "/");
  for (const value of ["//evil.example", "https://evil.example/", "/\\evil.example", "", "f1", " /f/1 "]) {
    assert.equal(sameSitePath(value), value === " /f/1 " ? "/f/1" : "", JSON.stringify(value));
  }
});

test("the theme route reads the referer through that validator", () => {
  const theme = route('app.get("/theme"');
  assert.match(theme, /themeBackTarget\(\{/);
  assert.match(theme, /referer: c\.req\.header\("referer"\) \?\? ""/);
  assert.match(theme, /baseUrl: publicBaseUrl\(c\.req\.raw\)/);
  assert.doesNotMatch(theme, /back\.startsWith\("\/"\)/, "the inline path check is what this replaced");
});

// ---------------------------------------------------------------------------
// T30 — the child-named pill is a disclosure, not a hover
// ---------------------------------------------------------------------------

const childNamed = { ...device, nickname_set_by: "child" };

test("a name the child chose explains itself on activation", () => {
  const html = devicePageOf({ device: childNamed });
  assert.match(html, /<details class="pill-note">/);
  assert.match(html, /<summary><span class="pill warn">named by the phone<\/span><\/summary>/);
  assert.match(html, /The child renamed this phone\. It is the name they chose, not one you set\./);
  assert.doesNotMatch(html, /title="The child renamed this phone/, "a title tooltip is not reachable by keyboard or touch");
});

test("the disclosure renders after the heading rather than inside it", () => {
  // <details> is flow content and a heading accepts phrasing content; a pill nested in
  // the <h1> is invalid markup that browsers repair in their own ways.
  const page = devicePageOf({ device: childNamed });
  assert.match(page, /<h1>Maddie phone<\/h1>\s*<details class="pill-note">/);
  const card = overview({ devices: [childNamed] });
  assert.match(card, /<h2><a href="\/f\/f1\/devices\/d1">Maddie phone<\/a><\/h2>\s*<details class="pill-note">/);
});

test("a name the parent chose is not explained", () => {
  assert.doesNotMatch(devicePageOf({ device: { ...device, nickname_set_by: "parent" } }), /pill-note/);
  assert.doesNotMatch(overview({ devices: [{ ...device, nickname_set_by: null }] }), /pill-note/);
});

// ---------------------------------------------------------------------------
// T37 — numeric keypads and non-destructive CSRF redirects
// ---------------------------------------------------------------------------

test("every number field asks for a numeric keyboard", () => {
  const pages = {
    "device page": devicePageOf(),
    "advanced collection": advancedPolicyPage({
      device,
      policy: { current_revision: 1 },
      revision: { revision: 1, body: { rules: { collection: { required: [] } } } },
      family,
      email: "parent@example.com",
      csrf: "csrf",
    }),
    requests: requestsPage({
      family,
      commands: [],
      devices: [device],
      email: "parent@example.com",
      csrf: "csrf",
      asks: [{ id: "r1", device_id: "d1", package_name: "com.example.app", minutes_requested: 15 }],
    }),
  };
  let seen = 0;
  for (const [name, html] of Object.entries(pages)) {
    for (const input of numberInputs(html)) {
      seen += 1;
      assert.match(input, /inputmode="numeric"/, `${name}: ${input}`);
    }
  }
  assert.ok(seen >= 4, `the pages should carry number fields at all (saw ${seen})`);
});

test("formErrorPath keeps the page and appends the reason", () => {
  assert.equal(formErrorPath("/f/f1"), "/f/f1?error=session");
  assert.equal(formErrorPath("/f/f1?notice=joined"), "/f/f1?notice=joined&error=session");
  assert.equal(formErrorPath("/f/f1#home"), "/f/f1?error=session#home");
  assert.equal(formErrorPath("/f/f1", "sync-request-expired"), "/f/f1?error=sync-request-expired");
  assert.equal(formErrorPath("//evil.example"), "/");
  assert.equal(formErrorPath("/f/f1", "not a reason"), "/f/f1?error=session");
});

test("no route answers a stale token itself any more", () => {
  // T37's other half. The refusal used to be written twenty-five times, and each copy had
  // to be read with its own redirect target. There is one guard now
  // (routes/middleware.js `csrfGuard`), so the count of copies in the routes is zero — and
  // this is the assertion that keeps it zero, because a new route that reintroduces the
  // idiom is a route whose refusal nobody reviewed.
  const branches = csrfBranches();
  assert.equal(branches.length, 0, `the comparison belongs to one guard; ${branches.length} copies remain`);
  // The source scan only knows the exact idiom, so the weaker shapes are named too.
  assert.doesNotMatch(source, /config\.csrfCookie\)\)\s*\{/, "a route still compares the cookie itself");
});

test("the redirect targets are the pages the forms live on", () => {
  // The destination is a value now, not a line in each route, so this is the table's
  // behaviour — including the advance/limits split, which is decided by which half of the
  // editor the form came from.
  /** @param {string} path @param {(name: string) => string} [field] */
  const target = (path, field = () => "") => formErrorTarget({ path, field }).path;

  assert.equal(target("/f/f1/pairing-code"), "/f/f1");
  assert.equal(target("/f/f1/devices/d1/restore-code"), "/f/f1/devices/d1");
  assert.equal(target("/f/f1/devices/d1/commands"), "/f/f1/devices/d1");
  // The answer goes back to the page it was given on, which `timeRequestReturnTarget` has
  // already narrowed to Requests or the asking phone's own page.
  assert.equal(target("/f/f1/time-requests/r1"), "/f/f1/requests");
  assert.equal(
    target("/f/f1/time-requests/r1", (name) => (name === "return_to" ? "/f/f1/devices/d1" : "")),
    "/f/f1/devices/d1",
  );
  // Either half of the policy editor: a stale token on the advanced form used to reload
  // the limits page, which is a page the parent was not looking at.
  assert.equal(target("/f/f1/devices/d1/policy"), "/f/f1/devices/d1/policy");
  assert.equal(
    target("/f/f1/devices/d1/policy", (name) => (name === "section" ? "advanced" : "")),
    "/f/f1/devices/d1/policy/advanced",
  );
  assert.equal(target("/account/sessions/end-all"), "/account/sessions");
  // The one path registered by this card: the magic-link button has no page of its own to
  // re-render, because its token is spent once, so it goes back to asking for a link.
  assert.equal(target("/auth/callback"), "/sign-in");
});

// ---------------------------------------------------------------------------
// The one-time handoffs (T40/T42) keep their shape through this module
// ---------------------------------------------------------------------------

test("the invite POST still redirects, and the link is rebuilt from the cookie", () => {
  const post = route('app.post("/f/:familyId/invite"');
  assert.match(post, /setCookie\(c, INVITE_CREATED_COOKIE/);
  assert.match(post, /return c\.redirect\(back, 303\)/, "no token in the Location header");
  const get = route('app.get("/f/:familyId"');
  assert.match(get, /inviteLink\(publicBaseUrl\(c\.req\.raw\), issued\.token\)/);
});

test("the restore POST redirects to the issued code anchor", () => {
  const post = route('app.post("/f/:familyId/devices/:deviceId/restore-code"');
  assert.match(post, /setCookie\(c, RESTORE_CODE_COOKIE/);
  assert.match(post, /return c\.redirect\(`\/f\/\$\{family\.id\}\/devices\/\$\{device\.id\}\/settings#device-restore-code`, 303\)/);
  assert.doesNotMatch(post, /\?[^`]*issued\.code/, "the code must not be placed in a query parameter");
});

// ---------------------------------------------------------------------------
// One name for one section: the invite panel
// ---------------------------------------------------------------------------

test("an invite link is a panel with a heading and a timestamp", () => {
  const expiresAt = new Date(Date.now() + 7 * 86400 * 1000).toISOString();
  const html = invitePanel({ csrf: "c", familyId: "f1", link: "https://portal.test/join/tok", expiresAt });

  assert.match(html, /<section class="panel" id="invite">\s*<h2>Add the other parent<\/h2>/);
  assert.match(html, new RegExp(`<time datetime="${expiresAt}" title="[^"]+ UTC">in 7 days</time>`));
  assert.match(html, /<code class="invite">https:\/\/portal\.test\/join\/tok<\/code>/);
  // The link is a bearer credential: it is in the page a signed-in parent asked for, and
  // nowhere else. A copy button would need a script, so the code element is the control.
  assert.doesNotMatch(html, /<script/);
});

test("before there is a link, the same section is a closed disclosure under the same name", () => {
  const idle = invitePanel({ csrf: "c", familyId: "f1" });
  assert.match(idle, /<details class="panel" id="invite">\s*<summary>Add the other parent<\/summary>/);
  assert.doesNotMatch(idle, /<details class="panel" id="invite"[^>]*\sopen/);
  assert.doesNotMatch(idle, /<h2>/, "one name for one section, not two");
  assert.match(idle, /<button type="submit">Create an invite link<\/button>/);
  // A refusal comes back to the same section rather than replacing the panel with a notice.
  const failed = invitePanel({ csrf: "c", familyId: "f1", error: "An invite could not be created just now. Try again." });
  assert.match(failed, /class="notice bad" role="alert"/);
  assert.match(failed, /Create an invite link/, "the form is still there to retry");
});
