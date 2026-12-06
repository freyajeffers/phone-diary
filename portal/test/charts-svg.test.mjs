// @ts-check
import assert from "node:assert/strict";
import test from "node:test";

import { CHART_MAX_DAYS, dailyScreenTimeChart, rhythmChart, topAppsChart } from "../src/lib/charts.js";
import { CSS, DEMO, statsPage } from "../src/views.js";

// A chart is a claim about a child's week, drawn on the server with no client script. These
// tests are the invariants that make that claim safe to publish: the picture is named and
// described, it carries no inline style the CSP would drop, its data exists again as a
// semantic table, and a day the phone never reported is not drawn as a quiet zero.

const PLOT_HEIGHT = 112;

/** @param {number} count @param {string} [from] */
function daysFrom(count, from = "2026-11-01") {
  const start = Date.parse(`${from}T00:00:00Z`);
  return Array.from({ length: count }, (_, index) => {
    const date = new Date(start + index * 24 * 60 * 60 * 1000).toISOString().slice(0, 10);
    return { date, seconds: 600 + index * 60, reported: true };
  });
}

const screen = () =>
  dailyScreenTimeChart({
    id: "screen-time",
    days: [
      { date: "2026-11-16", seconds: 3600, reported: true },
      { date: "2026-11-17", seconds: 7200, reported: true },
      { date: "2026-11-18", seconds: null, reported: false },
    ],
    caption: "Screen time by day",
  });

const rhythm = () =>
  rhythmChart({
    id: "rhythm",
    days: [
      { date: "2026-11-16", appOpens: 18, notifications: 21, locations: 2, screenTexts: 0, events: 41 },
      { date: "2026-11-17", appOpens: 25, notifications: 30, locations: 0, screenTexts: 1, events: 57 },
    ],
    caption: "Recorded events by day",
  });

const apps = () =>
  topAppsChart({
    id: "top-apps",
    apps: [
      { package: "com.example.video", label: "Video", seconds: 5400 },
      { package: "com.example.chat", label: "Chat", seconds: 7200 },
    ],
    caption: "Most used apps",
  });

test("every chart is one named image with a title before its description", () => {
  for (const [name, html] of [["screen", screen()], ["rhythm", rhythm()], ["apps", apps()]]) {
    assert.match(html, /role="img"/, `${name}: a chart is an image, not a decorative div`);
    const labelled = html.match(/aria-labelledby="([^"]+)"/)?.[1]?.split(" ") ?? [];
    assert.equal(labelled.length, 2, `${name}: named by its title and its description`);
    for (const id of labelled) {
      assert.ok(html.includes(`id="${id}"`), `${name}: aria-labelledby points at #${id}, which exists`);
    }
    const title = html.indexOf(`<title id="${labelled[0]}"`);
    const desc = html.indexOf(`<desc id="${labelled[1]}"`);
    assert.ok(title > -1 && desc > title, `${name}: <title> comes before <desc>`);
  }
});

test("a chart carries no inline style, no script and no remote reference", () => {
  for (const html of [screen(), rhythm(), apps()]) {
    // style-src 'self' silently drops an inline style; a dropped width is a bar that never
    // grows, so the module must not emit one at all.
    assert.doesNotMatch(html, /\sstyle=/);
    assert.doesNotMatch(html, /<script/i);
    assert.doesNotMatch(html, /https?:\/\//);
    assert.doesNotMatch(html, /\son[a-z]+=/i, "no inline event handler");
  }
});

test("paint is a class, or a pattern reference — never a custom property in an attribute", () => {
  for (const html of [screen(), rhythm(), apps()]) {
    const values = [...html.matchAll(/(?:fill|stroke)="([^"]*)"/g)].map((match) => match[1]);
    for (const value of values) {
      // Browsers parse presentation attributes with SVG's own grammar: fill="var(--accent)"
      // is dropped on the floor. Only a literal, currentColor or a url(#pattern) works.
      assert.ok(
        value === "currentColor" || value === "none" || /^url\(#[a-z0-9-]+\)$/.test(value),
        `unexpected paint value ${value}`,
      );
    }
  }
});

test("device-supplied text is escaped in the drawing, the description and the table", () => {
  const html = topAppsChart({
    id: "top-apps",
    apps: [{ package: 'com.example.<script>alert("x")</script>', label: '<script>alert("x")</script>', seconds: 600 }],
    caption: 'Apps & "friends"',
  });
  assert.doesNotMatch(html, /<script/);
  assert.match(html, /&lt;script&gt;/);
  assert.match(html, /Apps &amp; &quot;friends&quot;/);
});

test("a day the phone did not report is a gap, not a short bar", () => {
  const html = screen();
  assert.equal([...html.matchAll(/<rect class="chart-bar"/g)].length, 2, "two reported days, two bars");
  assert.equal([...html.matchAll(/<line class="chart-gap"/g)].length, 1, "one unreported day, one dashed mark");
  assert.match(
    html,
    /<time datetime="2026-11-18">Wed 18 Nov<\/time><\/th><td data-label="Screen time"><span class="meta">No report<\/span>/,
  );
  // The distinction the page's lede promises: no report is not zero, and the table says so.
  assert.doesNotMatch(html, /Wed 18 Nov<\/time><\/th><td><span aria-hidden="true">0m/);
});

test("bars are proportional and the tallest one fills the plot", () => {
  const html = dailyScreenTimeChart({
    id: "screen-time",
    days: [
      { date: "2026-11-16", seconds: 1800, reported: true },
      { date: "2026-11-17", seconds: 3600, reported: true },
      { date: "2026-11-18", seconds: 5400, reported: true },
    ],
  });
  const heights = [...html.matchAll(/<rect class="chart-bar" x="\d+" y="\d+" width="\d+" height="(\d+)"/g)].map(
    (match) => Number(match[1]),
  );
  assert.equal(heights.length, 3);
  assert.equal(Math.max(...heights), PLOT_HEIGHT, "the busiest day reaches the top of the plot");
  // Half an hour against an hour and a half is a third of the height, within rounding.
  assert.ok(Math.abs(heights[0] / heights[2] - 1 / 3) < 0.02);
});

test("a long window draws a readable number of bars and still lists every day", () => {
  const days = daysFrom(40);
  const html = dailyScreenTimeChart({ id: "screen-time", days, caption: "Screen time by day" });
  assert.equal([...html.matchAll(/<rect class="chart-bar"/g)].length, CHART_MAX_DAYS);
  assert.match(html, new RegExp(`The chart shows the most recent ${CHART_MAX_DAYS} days`));
  assert.equal([...html.matchAll(/<th scope="row">/g)].length, 40, "the table is the whole window");
});

test("every axis label fits inside the drawing", () => {
  // Found by looking at the rendered page, not by reading the code: the left gutter was 34
  // units and "1h 30m" right-aligned to it started at a negative x, so the browser clipped
  // the leading "1" and the ruler silently read "30m". 10px in this stylesheet measures
  // about 5.6 units per character for the glyphs these labels use.
  const html = dailyScreenTimeChart({
    id: "screen-time",
    days: [
      { date: "2026-11-16", seconds: 45000, reported: true },
      { date: "2026-11-17", seconds: 900, reported: true },
    ],
  });
  const labels = [...html.matchAll(/<text class="chart-label" x="(\d+)" y="[\d.]+" text-anchor="end">([^<]+)<\/text>/g)];
  assert.ok(labels.length >= 3, "the axis has labels to measure");
  for (const [, x, text] of labels) {
    const estimated = text.length * 5.6;
    assert.ok(Number(x) - estimated >= 0, `"${text}" starts at ${Number(x) - estimated}, outside the drawing`);
  }
});

test("empty data is a sentence, not an empty frame", () => {
  /** @type {Array<[string, RegExp]>} */
  const cases = [
    [dailyScreenTimeChart({ days: [] }), /No screen time has been reported/],
    [topAppsChart({ apps: [] }), /No app usage has been reported/],
    [rhythmChart({ days: [] }), /Nothing has been recorded/],
  ];
  for (const [html, words] of cases) {
    assert.doesNotMatch(html, /<svg/);
    assert.doesNotMatch(html, /<table/);
    assert.match(html, words);
  }
});

test("a window of reported zeroes is a table, not a frame of empty axes", () => {
  // "Reported zero" and "not reported" are different facts, and both are different from
  // "here is a chart". A phone that was never picked up has a row of 0m to show; drawing
  // axes with no bars in them would look exactly like the drawing that failed.
  const html = dailyScreenTimeChart({
    id: "screen-time",
    days: [
      { date: "2026-11-16", seconds: 0, reported: true },
      { date: "2026-11-17", seconds: 0, reported: true },
    ],
    caption: "Screen time by day",
  });
  assert.doesNotMatch(html, /<svg/);
  assert.match(html, /<caption>Screen time by day<\/caption>/);
  assert.match(html, /<span aria-hidden="true">0m<\/span>/);
});

test("the two-series chart separates its series by pattern, and names both in words", () => {
  const html = rhythm();
  assert.match(html, /<pattern id="rhythm-hatch"[^>]*patternTransform="rotate\(45\)"/);
  assert.match(html, /<line class="chart-hatch-line"/);
  assert.match(html, /<rect class="chart-bar-pattern" fill="url\(#rhythm-hatch\)"/);
  assert.match(html, /class="chart-legend"/);
  assert.match(html, /> App opens<\/span>/);
  assert.match(html, /> Notifications<\/span>/);
  // The key's swatches are decoration: the words beside them carry the meaning.
  assert.equal([...html.matchAll(/class="chart-key-svg"[^>]*aria-hidden="true"/g)].length, 2);
});

test("the by-day table states the numbers its columns are made of", () => {
  const html = rhythm();
  for (const column of ["Day", "App opens", "Notifications", "Locations and screen text", "Events"]) {
    assert.match(html, new RegExp(`<th scope="col">${column}</th>`));
  }
  assert.match(
    html,
    /<time datetime="2026-11-16">Mon 16 Nov<\/time><\/th><td data-label="App opens">18<\/td><td data-label="Notifications">21<\/td>/,
  );
  // Each cell names its column, because on a phone this table becomes one card per day
  // (`.table-cards`); the label is what stands in for the header row there.
  assert.match(html, /<td data-label="Events">41<div class="meter w70" aria-hidden="true"><\/div><\/td>/);
});

test("every chart is paired with a semantic table", () => {
  for (const [name, html] of [["screen", screen()], ["rhythm", rhythm()], ["apps", apps()]]) {
    assert.match(html, /<table class="chart-data table-cards">/, `${name}: a table beside the drawing`);
    assert.match(html, /<caption>[^<]+<\/caption>/, `${name}: a caption that says what the numbers are`);
    assert.match(html, /<th scope="col">/, `${name}: column headers with a scope`);
    assert.match(html, /<th scope="row">/, `${name}: a row header per day or app`);
  }
});

test("the app bars are ordered biggest first, whatever order the server sent", () => {
  const html = apps();
  const labels = [...html.matchAll(/<text class="chart-label" x="0" y="\d+">([^<]+)<\/text>/g)].map((m) => m[1]);
  assert.deepEqual(labels, ["Chat", "Video"]);
  assert.match(html, /Chat 2 hours, Video 1 hour 30 minutes/, "the description speaks the same order");
});

test("a package with no label is named, not spelled out at a parent", () => {
  // The seeded phone has no app inventory, so `top_apps[].label` is null and the old table
  // printed the bundle id. In the drawing that id was then clipped to "com.android.ch…".
  const page = statsPage({
    device: { id: "d1", nickname: "Child" },
    family: { id: "f1" },
    stats: { top_apps: [{ package: "com.android.chrome", seconds: 3600 }] },
    days: 7,
  });
  assert.match(page, />Chrome<\/text>/);
  assert.doesNotMatch(page, /com\.android\.ch\.\.\./);
});

test("a chart's ids are its own, so two on one page cannot collide", () => {
  const page = statsPage({
    device: { id: "d1", nickname: "Child" },
    family: { id: "f1" },
    stats: { daily: DEMO.days, mix: DEMO.mix, top_apps: DEMO.top_apps, health: DEMO.health },
    days: 5,
    screenTime: DEMO.screenTime,
  });
  const ids = [...page.matchAll(/\sid="([^"]+)"/g)].map((match) => match[1]);
  assert.equal(new Set(ids).size, ids.length, `duplicate id in ${ids.join(", ")}`);
  assert.ok(ids.includes("screen-time-title") && ids.includes("rhythm-title") && ids.includes("top-apps-title"));
});

test("the stats page draws all three charts from the rows it was given", () => {
  const page = statsPage({
    device: { id: "d1", nickname: "Child" },
    family: { id: "f1" },
    stats: { daily: DEMO.days, mix: DEMO.mix, top_apps: DEMO.top_apps, health: DEMO.health, timezone: "UTC" },
    days: 5,
    screenTime: DEMO.screenTime,
  });
  assert.equal([...page.matchAll(/role="img"/g)].length, 3, "screen time, by day, and most used");
  assert.match(page, /<h2>Screen time<\/h2>/);
  assert.match(page, /<h2>By day<\/h2>/, "the heading the e2e greps stays");
  assert.match(page, /<h2>Most used<\/h2>/);
  // The samples are invented but the shape is the real one: five days of screen time, with
  // the busiest day at the top of the axis rather than clipped.
  assert.match(page, /<desc id="screen-time-desc">Screen time on each of the last 5 days/);
});

test("the demo's invented screen time lines up with the days it invents", () => {
  assert.deepEqual(
    DEMO.screenTime.map((day) => day.date),
    DEMO.days.map((day) => day.local_date),
  );
  assert.ok(DEMO.screenTime.every((day) => day.reported && day.seconds > 0));
  const sorted = [...DEMO.screenTime].sort((a, b) => a.date.localeCompare(b.date));
  assert.deepEqual(DEMO.screenTime, sorted, "a time axis is written oldest first");
});

test("the meter is drawn at full strength and is never the only copy of the number", () => {
  assert.match(CSS, /\.meter \{[^}]*opacity: 1/);
  assert.doesNotMatch(CSS, /\.meter \{[^}]*opacity: \.35/, "35% failed 1.4.11's 3:1 for a graphical object");
  const html = rhythm();
  for (const meter of html.matchAll(/<div class="meter ([^"]*)"([^>]*)>/g)) {
    assert.match(meter[1], /^w\d+$/, "width comes from the five-percent ladder, never from an inline style");
    assert.match(meter[2], /aria-hidden="true"/, "the number is in the same cell; the bar is decoration");
  }
});

test("the stylesheet paints every chart class from a theme token", () => {
  for (const [selector, token] of [
    [".chart-bar", "var(--accent)"],
    [".chart-hatch-line", "var(--accent)"],
    [".chart-grid", "var(--line)"],
    [".chart-gap", "var(--muted)"],
    [".chart-label", "var(--muted)"],
    [".chart-value", "var(--fg)"],
  ]) {
    const rule = CSS.match(new RegExp(`\\${selector} \\{([^}]*)\\}`))?.[1] ?? "";
    assert.ok(rule.includes(token), `${selector} should read ${token}`);
  }
  // The hatched bar's own fill attribute must stay the only thing painting it.
  assert.doesNotMatch(CSS, /\.chart-bar-pattern \{[^}]*fill:/);
});
