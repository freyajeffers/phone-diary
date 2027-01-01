// @ts-check
// W02-32: the diary's own renderers, the allowance rule, the week strip, the five-mode
// highlight and the monochrome page.
//
// Four claims are asserted here, and each one is a thing a reader can lose:
//
//   1. The diary's renderers live in lib/diary-view.js and the page module imports them —
//      one home per renderer, not two copies drifting apart.
//   2. A chart that compares against a limit draws the limit as a dashed rule and hatches
//      only what stands above it, and a chart with no limit draws neither. The allowance
//      is a per-day number and the app chart sums a window, so the multiplication is
//      asserted rather than trusted.
//   3. A search hit is visible as a highlight in all five themes — the ink on it is AA text
//      and the wash itself clears 3:1 against the page and the card it sits on.
//   4. Paper is monochrome: every chart mark prints as ink, the hatch that separates a
//      series (and the spare above an allowance) survives, the numbers print whether or
//      not someone collapsed them, and a matched word keeps a mark that ink can carry.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import {
  count,
  dataTable,
  dateParts,
  dayCell,
  dayText,
} from "../src/lib/chart-helpers.js";
import { CHART_MAX_DAYS, dailyScreenTimeChart, topAppsChart } from "../src/lib/charts.js";
import { INTENSITY_DAYS, intensityStrip } from "../src/lib/intensity-strip.js";
import { CSS, THEME_NAMES, diaryPage, statsPage } from "../src/views.js";
import { viewsBundle } from "./source-bundle.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, "..", "..");
const viewsSource = viewsBundle();
const diarySource = readFileSync(join(root, "portal", "src", "lib", "diary-view.js"), "utf8");
const chartHelpersSource = readFileSync(join(root, "portal", "src", "lib", "chart-helpers.js"), "utf8");
const chartsSource = readFileSync(join(root, "portal", "src", "lib", "charts.js"), "utf8");
const stripSource = readFileSync(join(root, "portal", "src", "lib", "intensity-strip.js"), "utf8");

const PLOT_HEIGHT = 112;
const PLOT_TOP = 14;
const BASELINE = PLOT_TOP + PLOT_HEIGHT;

/** Relative luminance of a `#rrggbb` colour, per WCAG 2.x. @param {string} hex */
function luminance(hex) {
  const channels = [1, 3, 5].map((at) => parseInt(hex.slice(at, at + 2), 16) / 255);
  const [r, g, b] = channels.map((c) => (c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4));
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

/** WCAG contrast ratio between two `#rrggbb` colours. @param {string} a @param {string} b */
function contrast(a, b) {
  const [light, dark] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (light + 0.05) / (dark + 0.05);
}

/** The declarations of one `html.theme-<name> { … }` block, as a token map. @param {string} name */
function themeBlock(name) {
  const marker = `html.theme-${name} {`;
  const start = CSS.indexOf(marker);
  assert.notEqual(start, -1, `the stylesheet declares no ${marker}`);
  const end = CSS.indexOf("}", start);
  const body = CSS.slice(start + marker.length, end);
  /** @type {Record<string, string>} */
  const declared = {};
  for (const match of body.matchAll(/(--[a-z0-9-]+):\s*([^;]+);/g)) {
    declared[match[1]] = match[2].trim();
  }
  return declared;
}

/** The `@media print` block, comments and all removed, as one string. */
function printBlock() {
  const start = CSS.indexOf("@media print {");
  assert.notEqual(start, -1, "the stylesheet has no print block");
  return CSS.slice(start).replace(/\/\*[\s\S]*?\*\//g, " ");
}

const screen = () =>
  dailyScreenTimeChart({
    id: "screen-time",
    days: [
      { date: "2026-11-16", seconds: 3600, reported: true },
      { date: "2026-11-17", seconds: 7200, reported: true },
      { date: "2026-11-18", seconds: 1800, reported: true },
    ],
    budgetSeconds: 3600,
  });

const apps = (overrides = {}) =>
  topAppsChart({
    id: "top-apps",
    apps: [
      { package: "com.example.video", label: "Video", seconds: 30000, budgetSeconds: 3600 },
      { package: "com.example.chat", label: "Chat", seconds: 9000 },
    ],
    windowDays: 7,
    ...overrides,
  });

// ---------------------------------------------------------------------------
// 1. The diary has one home, and the page imports it
// ---------------------------------------------------------------------------

test("the diary's renderers live in diary-view.js and the page imports them", () => {
  for (const name of [
    "activityTimeline",
    "durationSpan",
    "filterChips",
    "highlight",
    "pageHref",
    "pager",
    "searchSection",
    "timeZoneBadge",
  ]) {
    assert.match(diarySource, new RegExp(`export function ${name}\\(`), `${name} is exported by diary-view.js`);
    assert.doesNotMatch(
      viewsSource,
      new RegExp(`function ${name}\\(`),
      `${name} is declared twice — the extraction left a copy behind`,
    );
  }
  // The empty state moved for the same reason, and is still reachable where it always was.
  assert.match(diarySource, /from "\.\/empty-state\.js"/);
  assert.match(viewsSource, /export \{ emptyState \} from "\.\/lib\/empty-state\.js";/);
});

test("shared chart date and table helpers live in chart-helpers.js with no duplicates", () => {
  for (const name of ["WEEKDAYS", "MONTHS"]) {
    assert.match(chartHelpersSource, new RegExp(`export const ${name}\\s*=`), `${name} is exported by chart-helpers.js`);
    assert.doesNotMatch(chartsSource, new RegExp(`const ${name}\\s*=`), `charts.js does not redeclare ${name}`);
    assert.doesNotMatch(stripSource, new RegExp(`const ${name}\\s*=`), `intensity-strip.js does not redeclare ${name}`);
  }
  for (const name of ["count", "dateParts", "weekdayIndex", "dayText", "dayCell", "emptyState", "dataTable"]) {
    assert.match(
      chartHelpersSource,
      new RegExp(`export function ${name}\\(`),
      `${name} is exported by chart-helpers.js`,
    );
    assert.doesNotMatch(chartsSource, new RegExp(`function ${name}\\(`), `charts.js does not redeclare ${name}`);
    assert.doesNotMatch(stripSource, new RegExp(`function ${name}\\(`), `intensity-strip.js does not redeclare ${name}`);
  }
  assert.match(chartsSource, /from "\.\/chart-helpers\.js"/);
  assert.match(stripSource, /from "\.\/chart-helpers\.js"/);
});

test("chart-helpers preserves non-ISO date, count, and table escaping edge cases", () => {
  assert.equal(dateParts("not-a-date"), null);
  assert.equal(dateParts(null), null);
  assert.equal(dayText("<script>"), "<script>");
  assert.equal(dayCell("<b>raw</b>"), "&lt;b&gt;raw&lt;/b&gt;");
  assert.doesNotMatch(dayCell("not-a-date"), /<time/);

  for (const bad of [NaN, Infinity, -Infinity, -5, 0, null, undefined, "abc"]) {
    assert.equal(count(bad), 0, `count(${String(bad)}) should return 0`);
  }
  assert.equal(count(2.6), 3);

  const html = dataTable({
    caption: 'A & "B"',
    columns: ["Day", 'Count & <"max">'],
    rows: [{ label: '<time datetime="2026-11-16">Mon 16 Nov</time>', cells: ['<span class="meta">0</span>'] }],
  });
  assert.match(html, /<caption>A &amp; &quot;B&quot;<\/caption>/);
  assert.match(html, /<th scope="col">Count &amp; &lt;&quot;max&quot;&gt;<\/th>/);
  assert.match(html, /data-label="Count &amp; &lt;&quot;max&quot;&gt;"/);
  assert.match(html, /<th scope="row"><time datetime="2026-11-16">Mon 16 Nov<\/time><\/th>/);
  assert.match(html, /<span class="meta">0<\/span><\/td>/);
});

test("the diary page draws the week it was given, and nothing when it has no counts", () => {
  const common = {
    device: { id: "d1", nickname: "Child" },
    entries: [],
    family: { id: "f1" },
    timeZone: "UTC",
  };
  const empty = diaryPage({ ...common, activity: [] });
  assert.doesNotMatch(empty, /<h2>This week<\/h2>/, "no counts, no frame pretending there were");

  const week = [
    { date: "2026-11-16", events: 12 },
    { date: "2026-11-17", events: 0 },
    { date: "2026-11-18", events: 40 },
  ];
  const page = diaryPage({ ...common, activity: [], week });
  assert.match(page, /<h2>This week<\/h2>/);
  assert.match(page, /role="img"/);
  assert.match(page, /How much was recorded, last 3 days/);
  // The zero day is an absence, drawn as an outlined empty cell rather than a short bar.
  assert.equal([...page.matchAll(/<rect class="chart-gap-cell"/g)].length, 1);
});

// ---------------------------------------------------------------------------
// 2. The allowance rule, and the hatch above it
// ---------------------------------------------------------------------------

test("a daily allowance is a dashed rule, and the part above it is hatched", () => {
  const html = screen();
  const rule = html.match(/<line class="chart-budget" x1="48" y1="(\d+)" x2="\d+" y2="\d+"\/>/);
  assert.ok(rule, "the allowance is drawn as its own dashed rule");
  // Both the rule and the hatch's first row sit on the same y: the hatch may not float.
  const solid = html.match(/<rect class="chart-bar" x="(\d+)" y="(\d+)" width="(\d+)" height="(\d+)" rx="2"\/>/g) ?? [];
  const hatched = html.match(/<rect class="chart-bar-pattern" fill="url\(#screen-time-hatch\)" x="(\d+)" y="(\d+)" width="(\d+)" height="(\d+)"\/>/);
  assert.ok(hatched, "the day over the allowance is hatched");
  assert.match(html, /<pattern id="screen-time-hatch"[^>]*patternTransform="rotate\(45\)"/);
  // The hatched band runs from the top of the bar down to the rule and stops there: the
  // solid part below it is the allowance itself, so the two edges are the same line.
  assert.equal(Number(hatched[2]) + Number(hatched[4]), Number(rule[1]), "the hatch ends on the rule it is measured from");
  assert.equal(Number(hatched[2]), PLOT_TOP, "the hatch starts at the top of the bar");
  assert.equal(Number(hatched[4]), Number(rule[1]) - PLOT_TOP);
  assert.ok(solid.length >= 2, "the days under the allowance keep a solid bar");
  // The caption of the table is not the place for it; the sentence under the drawing is.
  assert.match(html, /The dashed line is the allowance your app limits add up to: 1h 0m a day\./);
  assert.match(html, /not by itself a limit broken/, "a hatched bar explains itself in words");
});

test("a chart with no allowance draws no rule, no hatch and no sentence about one", () => {
  const html = dailyScreenTimeChart({
    id: "screen-time",
    days: [{ date: "2026-11-16", seconds: 3600, reported: true }],
  });
  assert.doesNotMatch(html, /chart-budget/);
  assert.doesNotMatch(html, /chart-bar-pattern/);
  assert.doesNotMatch(html, /allowance/);
});

test("the axis grows to hold the allowance, so the rule is never clipped off the plot", () => {
  const html = dailyScreenTimeChart({
    id: "screen-time",
    days: [
      { date: "2026-11-16", seconds: 1800, reported: true },
      { date: "2026-11-17", seconds: 1800, reported: true },
    ],
    // Two hours of allowance over half-hour days: the tallest bar is the rule's own axis top.
    budgetSeconds: 7200,
  });
  assert.match(html, /<line class="chart-budget" x1="48" y1="14"/, "the rule sits on the top of the plot");
  assert.match(html, /<text class="chart-label" x="44" y="17" text-anchor="end">2h 0m<\/text>/);
});

test("an app's daily limit becomes a window allowance before it is compared", () => {
  const html = apps();
  // 1h a day over a 7-day window is 7h of allowance, not 1h — the difference between
  // "this app broke its limit" and "this app exists for seven days".
  assert.match(html, /<th scope="col">Allowed, this window<\/th>/);
  assert.match(html, /7h/, "the allowance is the window's, and the table states it");
  // The bar is solid up to the allowance and hatched past it, with a tick at the boundary.
  const tick = html.match(/<line class="chart-budget" x1="(\d+)" x2="\d+" y1="\d+" y2="\d+"\/>/);
  assert.ok(tick, "the allowance is marked in the row even though the bar runs past it");
  const hatched = html.match(/<rect class="chart-bar-pattern" fill="url\(#top-apps-hatch\)" x="(\d+)" y="\d+" width="(\d+)"/);
  assert.ok(hatched, "the spare above the allowance is hatched");
  assert.equal(Number(hatched[1]), Number(tick[1]), "the hatch starts where the allowance does");
  assert.match(html, /Video used more than its limit allowed for this window/);
});

test("a chart describes only the marks it actually draws", () => {
  // An app under its allowance still gets the dashed mark — a limit a reader can only see
  // once it is broken teaches nothing — but nothing is hatched, so nothing may say it is.
  const html = topAppsChart({
    id: "top-apps",
    apps: [{ package: "com.example.chat", label: "Chat", seconds: 600, budgetSeconds: 3600 }],
    windowDays: 7,
  });
  assert.match(html, /class="chart-budget"/, "the allowance is still marked");
  // The mark is only drawable because the axis reaches the allowance: this bar is a
  // four-hundredth of its own limit, and a track scaled to the bar alone would put the
  // rule past the end of the drawing, where the chart would claim not to have it.
  const tick = html.match(/<line class="chart-budget" x1="(\d+)" x2="(\d+)"/);
  assert.ok(tick, "the allowance is drawn as a dashed rule");
  assert.equal(Number(tick[1]), 104 + 184, "the allowance sits at the end of a plot that spans it");
  assert.doesNotMatch(html, /chart-bar-pattern/, "nothing is hatched");
  assert.match(html, /The dashed mark in a row is that app&#39;s allowance for the same 7 days/);
  assert.doesNotMatch(html, /hatched/i, "the description may not claim a hatch that is not there");
  assert.doesNotMatch(html, /used more than its limit/);
});

test("a tick at the end of the track keeps its distance from the figure", () => {
  // The allowance is drawn at the axis edge when it is the largest number in the drawing,
  // which is exactly where a full bar stops. Four units of white between that rule and the
  // duration is one crowded glyph at a phone's width, so the figure column starts clear.
  const html = topAppsChart({
    id: "top-apps",
    apps: [{ package: "com.example.chat", label: "Chat", seconds: 600, budgetSeconds: 3600 }],
    windowDays: 7,
  });
  const tick = html.match(/<line class="chart-budget" x1="(\d+)"/);
  assert.ok(tick, "the allowance is drawn");
  const value = html.match(/<text class="chart-value" x="(\d+)"/);
  assert.ok(value, "the figure is drawn");
  const gap = Number(value[1]) - Number(tick[1]);
  assert.ok(gap >= 10, `the figure starts ${gap} units after the rule, not on top of it`);
});

test("a policy body the portal cannot read costs the allowance, not the page", () => {
  // The body comes from the database and is validated on publish, but a stats page must not
  // 500 because one row is shaped wrong: no budgets means no line, which is the honest
  // drawing of "the portal cannot say what the limits are".
  const page = statsPage({
    device: { id: "d1", nickname: "Child" },
    family: { id: "f1" },
    days: 7,
    stats: { daily: [], mix: {}, top_apps: [], health: {} },
    screenTime: [{ date: "2026-11-16", seconds: 3600, reported: true }],
    revision: { revision: 1, body: { rules: { apps: { "com.example.chat": 3600 } } } },
  });
  assert.doesNotMatch(page, /chart-budget/);
  assert.doesNotMatch(page, /Allowed, this window/);
});

test("an app with no rule has no allowance and is never hatched", () => {
  const html = topAppsChart({
    id: "top-apps",
    apps: [{ package: "com.example.chat", label: "Chat", seconds: 9000 }],
    windowDays: 7,
  });
  assert.doesNotMatch(html, /chart-budget/);
  assert.doesNotMatch(html, /chart-bar-pattern/);
  assert.doesNotMatch(html, /Allowed, this window/);
});

test("the stats page takes the allowance from the policy it is showing", () => {
  const device = { id: "d1", nickname: "Child" };
  const stats = {
    daily: [],
    mix: {},
    top_apps: [{ package: "com.example.video", label: "Video", seconds: 30000 }],
    health: {},
    timezone: "UTC",
  };
  const bare = statsPage({ device, stats, family: { id: "f1" }, days: 7 });
  assert.doesNotMatch(bare, /The dashed line/, "no policy means no allowance to draw");

  const revision = {
    revision: 4,
    body: {
      rules: {
        apps: [
          { package: "com.example.video", daily_budget_seconds: 3600 },
          { package: "com.example.chat", daily_budget_seconds: 1800 },
          // Unlimited and blocked: neither is a number to compare foreground time against.
          { package: "com.example.unlimited" },
          { package: "com.example.blocked", daily_budget_seconds: 0 },
        ],
        exceptions: [{ kind: "emergency_calling" }],
      },
    },
  };
  const page = statsPage({
    device,
    stats,
    family: { id: "f1" },
    days: 7,
    screenTime: [{ date: "2026-11-16", seconds: 3600, reported: true }],
    revision,
  });
  // 1h + 30m of limits is an hour and a half of allowance a day; the app chart, which sums
  // the window, shows the same 1h as 7h.
  assert.match(page, /The dashed line is the allowance your app limits add up to: 1h 30m a day\./);
  assert.match(page, /7h 0m/, "the one limited app's allowance is multiplied by the window");
});

// ---------------------------------------------------------------------------
// 3. The week strip
// ---------------------------------------------------------------------------

test("the strip draws one bar per day, capped at a week, and lists every day it was given", () => {
  const days = Array.from({ length: 10 }, (_, index) => ({
    date: `2026-11-${String(10 + index).padStart(2, "0")}`,
    events: index === 9 ? 0 : 5 + index,
  }));
  const html = intensityStrip({ id: "diary-week", days, caption: "How much was recorded" });
  assert.equal([...html.matchAll(/<rect class="chart-bar"/g)].length, INTENSITY_DAYS - 1, "seven days of bars, one of them empty");
  assert.equal([...html.matchAll(/<rect class="chart-gap-cell"/g)].length, 1, "the quiet day is an absence, not a short bar");
  assert.match(html, new RegExp(`The strip shows the most recent ${INTENSITY_DAYS} days`));
  assert.equal([...html.matchAll(/<th scope="row">/g)].length, days.length, "the table is the whole window");
});

test("the strip is one named image with a table, and no inline style", () => {
  const html = intensityStrip({
    id: "diary-week",
    days: [{ date: "2026-11-16", events: 3 }, { date: "2026-11-17", events: 9 }],
  });
  assert.match(html, /role="img"/);
  assert.match(html, /aria-labelledby="diary-week-title diary-week-desc"/);
  assert.match(html, /<desc id="diary-week-desc">How much was recorded on each of the last 2 days, tallest is 9 on Tue 17 Nov\.<\/desc>/);
  assert.match(html, /<details class="chart-table" open>/);
  assert.match(html, /<th scope="col">Day<\/th><th scope="col">Events recorded<\/th>/);
  assert.match(
    html,
    /<th scope="row"><time datetime="2026-11-17">Tue 17 Nov<\/time><\/th><td data-label="Events recorded">9<\/td>/,
  );
  assert.doesNotMatch(html, /\sstyle=/);
});

test("a week with nothing in it is the table, not a row of empty frames", () => {
  const html = intensityStrip({
    id: "diary-week",
    days: [{ date: "2026-11-16", events: 0 }, { date: "2026-11-17", events: 0 }],
  });
  assert.doesNotMatch(html, /<svg/);
  assert.match(html, /Nothing recorded/);
});

// ---------------------------------------------------------------------------
// 4. Five-mode highlights
// ---------------------------------------------------------------------------

test("a search hit is painted from a token in all five themes", () => {
  assert.deepEqual([...THEME_NAMES], ["light", "dark", "oled", "hc-light", "hc-dark"]);
  const rule = CSS.match(/\n\s*mark \{([^}]*)\}/)?.[1] ?? "";
  assert.match(rule, /background: var\(--mark\)/, "the wash is a token, so five modes can paint it");
  assert.match(rule, /color: var\(--on-mark\)/);
  for (const name of THEME_NAMES) {
    const tokens = themeBlock(name);
    assert.match(tokens["--mark"] ?? "", /^#[0-9a-f]{6}$/i, `${name} declares --mark`);
    assert.match(tokens["--on-mark"] ?? "", /^#[0-9a-f]{6}$/i, `${name} declares --on-mark`);
  }
});

test("a match is legible and visible in every mode: AA ink, and a wash you can see", () => {
  for (const name of THEME_NAMES) {
    const tokens = themeBlock(name);
    const mark = tokens["--mark"];
    const ink = tokens["--on-mark"];
    assert.ok(contrast(ink, mark) >= 4.5, `${name}: the words on the highlight are ordinary text (${contrast(ink, mark).toFixed(2)}:1)`);
    // WCAG 1.4.11: a highlight is a graphical state indicator, so the wash itself has to
    // be distinguishable from what it is drawn on — page and card alike.
    assert.ok(contrast(mark, tokens["--bg"]) >= 3, `${name}: the highlight is visible on the page (${contrast(mark, tokens["--bg"]).toFixed(2)}:1)`);
    assert.ok(contrast(mark, tokens["--card"]) >= 3, `${name}: the highlight is visible on a card (${contrast(mark, tokens["--card"]).toFixed(2)}:1)`);
  }
});

test("forced colours keep the highlight a highlight", () => {
  const start = CSS.indexOf("@media (forced-colors: active)");
  assert.notEqual(start, -1);
  const block = CSS.slice(start, CSS.indexOf("prefers-reduced-motion", start));
  assert.match(block, /mark \{ background: Highlight; color: HighlightText; \}/);
});

// ---------------------------------------------------------------------------
// 5. Paper
// ---------------------------------------------------------------------------

test("every chart mark prints as ink, and the hatch that separates the series survives", () => {
  const print = printBlock();
  assert.match(print, /\.chart-bar, \.chart-value, \.chart-label \{ fill: #000; \}/);
  assert.match(print, /\.chart-hatch-line, \.chart-grid, \.chart-gap, \.chart-budget \{ stroke: #000; \}/);
  // The hatch's paint is an attribute, url(#…), and it must not be replaced by an ink rule:
  // a black pattern on a black bar is a bar, and the two series would merge on paper.
  assert.doesNotMatch(print, /\.chart-bar-pattern \{/);
  assert.doesNotMatch(print, /var\(--(?:bg|fg|card|accent|mark|muted)\)/, "print inherits none of the screen's colours");
});

test("the numbers print whether or not the disclosure was collapsed", () => {
  const print = printBlock();
  assert.match(print, /\.chart-table::details-content \{ content-visibility: visible; \}/);
  assert.match(print, /\.chart-table > summary \{ display: none; \}/);
  assert.match(print, /break-inside: avoid/);
});

test("a matched word prints as a rule under it, because a browser drops the wash", () => {
  const print = printBlock();
  const rule = print.match(/\n\s*mark \{([^}]*)\}/)?.[1] ?? "";
  assert.match(rule, /background: #fff/, "print backgrounds are off by default; the wash is not the cue");
  assert.match(rule, /color: #000/);
  assert.match(rule, /text-decoration: underline/);
});

// ---------------------------------------------------------------------------
// The page still keeps its promises
// ---------------------------------------------------------------------------

test("the stats page's three charts keep their ids, their names and their tables", () => {
  const page = statsPage({
    device: { id: "d1", nickname: "Child" },
    family: { id: "f1" },
    stats: {
      daily: [{ local_date: "2026-11-16", events: 4, app_opens: 2, notifications: 2 }],
      mix: { notifications: 2 },
      // Over its window allowance (30 minutes a day, seven days), so this chart hatches
      // too and the two drawings' pattern ids are both in play at once.
      top_apps: [{ package: "com.example.video", label: "Video", seconds: 30000 }],
      health: {},
      timezone: "UTC",
    },
    days: 7,
    screenTime: [{ date: "2026-11-16", seconds: 3600, reported: true }],
    revision: { revision: 1, body: { rules: { apps: [{ package: "com.example.video", daily_budget_seconds: 1800 }] } } },
  });
  assert.equal([...page.matchAll(/role="img"/g)].length, 3, "screen time, by day, and most used");
  assert.equal([...page.matchAll(/<details class="chart-table" open>/g)].length, 3, "each drawing carries its numbers");
  const ids = [...page.matchAll(/\sid="([^"]+)"/g)].map((match) => match[1]);
  assert.equal(new Set(ids).size, ids.length, `duplicate id in ${ids.join(", ")}`);
  assert.match(page, /screen-time-title/);
  // A bar over the line needs the hatch, and the app chart's own hatch is a different id:
  // one id per drawing, or the second chart's pattern would repaint the first's bars.
  assert.ok(ids.includes("screen-time-hatch"));
  assert.ok(ids.includes("top-apps-hatch"));
});

test("no chart grows past the days it can draw without losing a bar", () => {
  const days = Array.from({ length: 40 }, (_, index) => ({
    date: new Date(Date.UTC(2026, 10, 1 + index)).toISOString().slice(0, 10),
    seconds: 600,
    reported: true,
  }));
  const html = dailyScreenTimeChart({ id: "screen-time", days });
  assert.equal([...html.matchAll(/<rect class="chart-bar"/g)].length, CHART_MAX_DAYS);
});
