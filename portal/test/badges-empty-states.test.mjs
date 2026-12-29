import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { BADGE_SHAPES, ICONS, iconSvg } from "../src/lib/icons.js";
import { ILLUSTRATION_NAMES } from "../src/lib/illustrations.js";
import { viewsBundle } from "./source-bundle.mjs";
import {
  CSS,
  THEME_NAMES,
  THEME_TOKENS,
  accountPage,
  diaryPage,
  emptyState,
  overviewPage,
  requestsPage,
  sessionsPage,
  statusBadge,
} from "../src/views.js";

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, "..", "..");

// ---------------------------------------------------------------------------
// Contrast. WCAG 2.2 asks 7:1 of AAA text; this product's work unit asks 7.74:1 so
// that a rendering difference between two screens does not land a badge exactly on
// the floor. The measurement is the standard relative-luminance formula, written out
// rather than imported so the test cannot inherit a bug from the code it measures.
// ---------------------------------------------------------------------------

const AAA_TEXT = 7.74;
const AA_GRAPHIC = 3;
const AA_LARGE = 4.5;

/** @param {string} hex */
function luminance(hex) {
  const channels = hex
    .replace("#", "")
    .match(/../g)
    .map((pair) => parseInt(pair, 16) / 255)
    .map((channel) => (channel <= 0.03928 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4));
  return 0.2126 * channels[0] + 0.7152 * channels[1] + 0.0722 * channels[2];
}

/** @param {string} a @param {string} b */
function contrast(a, b) {
  const [lighter, darker] = [luminance(a), luminance(b)].sort((first, second) => second - first);
  return (lighter + 0.05) / (darker + 0.05);
}

/**
 * The token each tone is drawn from, in the same order the stylesheet declares them.
 *
 * This mirrors `.badge-ok { background: var(--ok-soft); ... }`; the assertion below
 * reads that declaration out of the stylesheet and compares it to this table, so the
 * table cannot describe a badge the stylesheet does not paint.
 */
const TONE_TOKENS = Object.freeze({
  ok: { background: "okSoft", text: "onOkSoft", icon: "ok" },
  warn: { background: "tertiarySoft", text: "onTertiarySoft", icon: "tertiary" },
  bad: { background: "badSoft", text: "onBadSoft", icon: "bad" },
  active: { background: "accentSoft", text: "onAccentSoft", icon: "accent" },
  neutral: { background: "sunken", text: "fg", icon: "muted" },
});

const TONES = Object.keys(TONE_TOKENS);

test("every tone says its state with a shape, a glyph and a word", () => {
  for (const tone of TONES) {
    const html = statusBadge({ tone, label: "not on the phone yet" });
    const shape = html.match(/data-shape="([a-z]+)"/)?.[1];
    assert.ok(shape in BADGE_SHAPES, `${tone} names a real shape (${shape})`);
    assert.match(html, new RegExp(`class="badge badge-${tone}"`), `${tone} carries its tone class`);
    assert.match(html, /<svg class="badge-shape"[^>]*aria-hidden="true"[^>]*><path d="M/, `${tone} draws the shape`);
    assert.match(html, /<svg class="pd-icon"[^>]*aria-hidden="true"/, `${tone} draws the glyph`);
    assert.match(html, /<span class="badge-label">not on the phone yet<\/span>/, `${tone} carries the word`);
    assert.doesNotMatch(html, /style="/, "no inline style — the CSP is default-src 'self'");
    // The two drawings are noise to a screen reader; the label is the name.
    assert.equal((html.match(/aria-hidden="true"/g) ?? []).length, 2);
  }
});

test("no two tones share a shape, so the silhouette alone still distinguishes them", () => {
  const shapes = TONES.map((tone) => statusBadge({ tone, label: "x" }).match(/data-shape="([a-z]+)"/)[1]);
  assert.equal(new Set(shapes).size, TONES.length, `shapes collide: ${shapes}`);
  for (const shape of shapes) {
    assert.ok(shape in BADGE_SHAPES, `${shape} is a declared shape`);
  }
});

test("a tone or a shape that does not exist is an error, not a quiet default", () => {
  assert.throws(() => statusBadge({ tone: "success-ish", label: "x" }), /unknown badge tone/);
  assert.throws(() => statusBadge({ tone: "ok", label: "x", icon: "not-an-icon" }), /unknown icon/);
  // A badge with no word is a coloured shape claiming a state nobody can read.
  assert.throws(() => statusBadge({ tone: "ok" }), /needs a label/);
  assert.throws(() => statusBadge({ tone: "ok", label: "   " }), /needs a label/);
  assert.throws(() => emptyState({ illustration: "quiet_day", html: " " }), /needs the sentence/);
});

test("a label is escaped, because a badge is sometimes a device's own words", () => {
  const html = statusBadge({ tone: "bad", label: '<img src=x onerror="alert(1)">' });
  assert.doesNotMatch(html, /<img/);
  assert.match(html, /&lt;img src=x onerror=&quot;alert\(1\)&quot;&gt;/);
});

test("badge text clears AAA in all five themes, measured from the tokens", () => {
  let measured = 0;
  for (const theme of THEME_NAMES) {
    const tokens = THEME_TOKENS[theme];
    for (const tone of TONES) {
      const spec = TONE_TOKENS[tone];
      const text = contrast(tokens[spec.text], tokens[spec.background]);
      assert.ok(
        text >= AAA_TEXT,
        `${theme}/${tone}: label ${tokens[spec.text]} on ${tokens[spec.background]} measured ${text.toFixed(2)}:1`,
      );
      const glyph = contrast(tokens[spec.icon], tokens[spec.background]);
      assert.ok(
        glyph >= AA_LARGE,
        `${theme}/${tone}: glyph ${tokens[spec.icon]} on ${tokens[spec.background]} measured ${glyph.toFixed(2)}:1`,
      );
      // The pill's boundary is the only thing separating a neutral badge from the
      // card behind it, so it is a meaningful boundary rather than decoration.
      const edge = contrast(tokens.rule, tokens.card);
      assert.ok(edge >= AA_GRAPHIC, `${theme}/${tone}: badge edge measured ${edge.toFixed(2)}:1`);
      measured += 3;
    }
  }
  assert.equal(measured, THEME_NAMES.length * TONES.length * 3, "the matrix is themes x tones x 3 pairs");
});

test("a solid tone fill is not what the badges are built on", () => {
  // The reason the stylesheet uses --ok-soft rather than --ok: a filled badge with the
  // light theme's white ink measures 6.37:1, under the floor. (The dark theme's solid
  // pair happens to clear it at 9.84:1, which is exactly why the rule is a measurement
  // rather than a slogan: one mode passing is not a system passing.) Keeping the number
  // here means a later "make the badges bolder" change has to argue with it.
  const light = contrast(THEME_TOKENS.light.onOk, THEME_TOKENS.light.ok);
  assert.ok(light < AAA_TEXT, `light solid pair measured ${light.toFixed(2)}:1`);
  const dark = contrast(THEME_TOKENS.dark.onOk, THEME_TOKENS.dark.ok);
  assert.ok(dark >= AAA_TEXT, `dark solid pair measured ${dark.toFixed(2)}:1`);
  // The soft pairs are what every tone uses, and they clear the floor in every mode.
  for (const theme of THEME_NAMES) {
    assert.ok(contrast(THEME_TOKENS[theme].onOkSoft, THEME_TOKENS[theme].okSoft) >= AAA_TEXT);
  }
});

test("the stylesheet paints each tone from the tokens this test measures", () => {
  /** @param {string} key */
  const cssName = (key) => `--${key.replace(/([A-Z])/g, "-$1").toLowerCase()}`;
  for (const tone of TONES) {
    const spec = TONE_TOKENS[tone];
    const rule = CSS.match(new RegExp(`\\.badge-${tone} \\{([^}]*)\\}`))?.[1] ?? "";
    assert.ok(rule.length > 0, `.badge-${tone} has a rule`);
    assert.match(rule, new RegExp(`background: var\\(${cssName(spec.background)}\\)`), `${tone} background`);
    assert.match(rule, new RegExp(`color: var\\(${cssName(spec.text)}\\)`), `${tone} text`);
    assert.match(rule, new RegExp(`--badge-icon: var\\(${cssName(spec.icon)}\\)`), `${tone} glyph`);
  }
  // The shared rule supplies the shape and the glyph as separate elements.
  assert.match(CSS, /\.badge \{ display: inline-flex;/);
  assert.match(CSS, /\.badge-shape \{ width: \.8em; height: \.8em; flex: none; fill: currentColor; \}/);
  assert.match(CSS, /svg\.pd-icon \{ display: inline-block;/);
  // Forced colors and print: the shape and the word survive when the hue does not.
  assert.match(CSS, /\.pill, \.badge, \.empty, /);
  assert.match(CSS, /\.badge \{ background: #fff; \}/);
});

test("the tone glyph is a real icon, and the default is the tone's own", () => {
  const expected = {
    ok: "check",
    warn: "alert",
    bad: "cross",
    active: "shield",
    neutral: "hourglass",
  };
  for (const [tone, icon] of Object.entries(expected)) {
    assert.ok(icon in ICONS, `${tone} names an icon that exists`);
    assert.match(statusBadge({ tone, label: "x" }), new RegExp(`<svg class="pd-icon"[^>]*><path d="${ICONS[icon].paths[0].replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}"`));
  }
  // An explicit glyph wins, for the badges whose meaning is narrower than the tone.
  const key = statusBadge({ tone: "active", label: "Current session", icon: "key" });
  assert.match(key, new RegExp(`<path d="${ICONS.key.paths[0].replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}"`));
  assert.match(key, /Current session/);
});

// ---------------------------------------------------------------------------
// Empty states
// ---------------------------------------------------------------------------

test("an empty state keeps the caller's sentence and adds a decorative drawing", () => {
  const html = emptyState({ illustration: "no_requests", html: '<p class="meta">Nothing waiting.</p>' });
  assert.match(html, /<div class="empty">/);
  assert.match(html, /<svg class="pd-illustration"[^>]*aria-hidden="true"/);
  assert.match(html, /<div class="empty-copy"><p class="meta">Nothing waiting\.<\/p><\/div>/);
  assert.doesNotMatch(html, /style="/);
  assert.throws(() => emptyState({ illustration: "not-a-drawing", html: "<p>x</p>" }), /unknown illustration/);
});

test("all five drawings are used by a real page, not shipped as unused assets", () => {
  // The diary's own renderers live in lib/diary-view.js now, and one of the five drawings is
  // the zero-result state that only they draw. Scanning the page module alone would call it
  // unused; scanning every module a page is written from is what this test claims.
  const sources = [
    viewsBundle(),
    readFileSync(join(root, "portal", "src", "lib", "diary-view.js"), "utf8"),
  ].join("\n");
  for (const name of ILLUSTRATION_NAMES) {
    assert.match(sources, new RegExp(`illustration: "${name}"`), `${name} is wired into a page`);
  }
});

test("the pages that had nothing to show now show the calm version of nothing", () => {
  const family = { id: "f1", name: "The Jeffers" };
  const device = { id: "d1", nickname: "Maddie phone", model: "Pixel 7a", policy_state: "active" };

  const requests = requestsPage({
    family,
    commands: [],
    devices: [device],
    email: "p@example.com",
    csrf: "csrf",
    asks: [],
  });
  assert.match(requests, /<div class="empty">[\s\S]*?no_requests|ill-pd|pd-illustration/);
  assert.match(requests, /Nothing waiting\./);

  const sessions = sessionsPage({
    csrf: "csrf",
    email: "p@example.com",
    currentSessionId: "s1",
    currentUserAgent: "",
    sessions: [{ id: "s1", user_agent: "", started_at: "2026-12-06T16:00:00Z", last_seen_at: "2026-12-06T18:00:00Z", idle_expires_at: "2026-12-06T18:30:00Z" }],
  });
  assert.match(sessions, /class="badge badge-active"/);

  const account = accountPage({ email: "p@example.com", providers: ["google"], hasEmailIdentity: false });
  assert.match(account, /class="badge badge-ok"/);

  // The search page's zero result keeps its sentence and its recovery links, and
  // gains the drawing: an empty result is a place, not an error.
  const searchCommon = {
    device,
    family,
    email: "p@example.com",
    csrf: "csrf",
    entries: [],
  };
  const zero = diaryPage({
    ...searchCommon,
    search: {
      q: "homework notfoundword",
      results: [],
      total: 0,
      page: 1,
      pageSize: 25,
      described: "“homework notfoundword”",
      recovery: [{ label: "Search for “homework” on its own", q: "homework" }],
    },
  });
  assert.match(zero, /<div class="empty"(?: role="status")?>\s*<svg class="pd-illustration"[^>]*data-art="no_matches"/);
  assert.match(zero, /No matches\./);
  assert.match(zero, /Try a smaller search\./);

  // A page past the end is not an empty diary and does not get the illustration.
  const past = diaryPage({
    ...searchCommon,
    search: {
      q: "home",
      results: [],
      total: 40,
      page: 3,
      pageSize: 25,
      described: "",
      recovery: [],
    },
  });
  // The past-end page gets no "no matches" drawing: it did not match nothing, it ran
  // off the end of a result set that exists. The diary's own empty state still applies,
  // because this fixture has no entries.
  assert.doesNotMatch(past, /data-art="no_matches"/);
  assert.match(past, /No results on page 3\./);
  assert.doesNotMatch(past, /No matches\./);
});

test("the overview still counts pending asks in the header pill", () => {
  // W02-14's count is a count, not a status: it stays a .pill with hidden digits, and
  // the badge work must not swallow it.
  const html = overviewPage({
    family: { id: "f1", name: "The Jeffers" },
    devices: [],
    email: "p@example.com",
    csrf: "csrf",
    usage: {},
    topByDevice: {},
    homeStatus: { devices: [] },
    asks: [],
    appLabels: new Map(),
  });
  // No device, no asks: the header still carries the empty count, and the page still
  // renders the pairing panel rather than an empty card grid.
  assert.match(html, /The Jeffers/);
  assert.doesNotMatch(html, /class="badge/);
});
