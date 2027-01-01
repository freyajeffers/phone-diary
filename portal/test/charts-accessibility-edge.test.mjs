// @ts-check
import assert from "node:assert/strict";
import test from "node:test";

import { dailyScreenTimeChart, rhythmChart, topAppsChart } from "../src/lib/charts.js";

/** @param {string} html */
function chartSvg(html) {
  const matches = [...html.matchAll(/<svg class="chart-svg"[^>]*>[\s\S]*?<\/svg>/g)];
  assert.equal(matches.length, 1, "one inline chart SVG is rendered");
  return matches[0][0];
}

/** @param {string} html */
function dataTable(html) {
  const match = html.match(/<table class="chart-data table-cards">[\s\S]*?<\/table>/);
  assert.ok(match, "the chart has a semantic table fallback");
  return match[0];
}

/** @param {string} html @param {string} caption @param {string[]} columns @param {number} rows */
function assertTableShape(html, caption, columns, rows) {
  const table = dataTable(html);
  assert.ok(table.includes(`<caption>${caption}</caption>`), `${caption} is the table caption`);
  for (const column of columns) {
    assert.match(table, new RegExp(`<th scope="col">${column}<\\/th>`), `${column} is a table header`);
  }
  assert.equal((table.match(/<th scope="row">/g) ?? []).length, rows, "one row header per plotted datum");
}

/** @param {string} name @param {string} html */
function assertAccessibleChart(name, html) {
  const svg = chartSvg(html);
  assert.match(svg, /^<svg class="chart-svg"[^>]*role="img"/s, `${name}: the chart is an inline image`);
  const labelled = svg.match(/aria-labelledby="([^"]+)"/)?.[1]?.split(" ") ?? [];
  assert.equal(labelled.length, 2, `${name}: title and description ids are both referenced`);
  const title = svg.match(new RegExp(`<title id="${labelled[0]}">([^<]+)<\\/title>`));
  const desc = svg.match(new RegExp(`<desc id="${labelled[1]}">([^<]+)<\\/desc>`));
  assert.ok(title?.[1], `${name}: the SVG has an accessible name`);
  assert.ok(desc?.[1], `${name}: the SVG has an accessible description`);
  assert.ok(svg.indexOf(`<title id="${labelled[0]}"`) < svg.indexOf(`<desc id="${labelled[1]}"`));
  assert.match(html, /<table class="chart-data table-cards">/, `${name}: the data table is in the fallback`);
}

const screen = dailyScreenTimeChart({
  id: "screen-time-edge",
  days: [
    { date: "2026-11-16", seconds: 3600, reported: true },
    { date: "2026-11-17", seconds: 7200, reported: true },
    { date: "2026-11-18", seconds: null, reported: false },
  ],
  caption: "Screen time by day",
});

const rhythm = rhythmChart({
  id: "rhythm-edge",
  days: [
    { date: "2026-11-16", appOpens: 18, notifications: 21, locations: 2, screenTexts: 0, events: 41 },
    { date: "2026-11-17", appOpens: 25, notifications: 30, locations: 0, screenTexts: 1, events: 57 },
  ],
  caption: "Recorded events by day",
});

const apps = topAppsChart({
  id: "apps-edge",
  apps: [
    { package: "com.example.video", label: "Video", seconds: 5400 },
    { package: "com.example.chat", label: "Chat", seconds: 7200 },
  ],
  caption: "Most used apps",
});

test("each stats chart has an inline accessible SVG and a data-complete table fallback", () => {
  assertAccessibleChart("screen time", screen);
  assertTableShape(screen, "Screen time by day", ["Day", "Screen time"], 3);
  assert.match(screen, /<rect class="chart-bar"/, "screen time has plotted bars");
  assert.deepEqual(
    [...chartSvg(screen).matchAll(/<rect class="chart-bar"[^>]*height="(\d+)"/g)].map((match) => Number(match[1])),
    [56, 112],
    "the SVG bar heights represent the table's 1-hour and 2-hour rows",
  );
  assert.equal((screen.match(/<line class="chart-gap"/g) ?? []).length, 1);
  assert.match(screen, /<td data-label="Screen time"><span aria-hidden="true">1h 0m<\/span>/);
  assert.match(screen, /<td data-label="Screen time"><span aria-hidden="true">2h 0m<\/span>/);
  assert.match(screen, /<span class="meta">No report<\/span>/);
  assert.match(chartSvg(screen), /the most was Tue 17 Nov at 2 hours/);

  assertAccessibleChart("rhythm", rhythm);
  assertTableShape(
    rhythm,
    "Recorded events by day",
    ["Day", "App opens", "Notifications", "Locations and screen text", "Events"],
    2,
  );
  assert.match(rhythm, /<td data-label="App opens">18<\/td><td data-label="Notifications">21<\/td>/);
  assert.deepEqual(
    [...chartSvg(rhythm).matchAll(/<rect class="chart-(?:bar|bar-pattern)"[^>]*height="(\d+)"/g)].map((match) => Number(match[1])),
    [34, 39, 47, 56],
    "the SVG stacks the table's open and notification counts in order",
  );
  assert.match(rhythm, /<td data-label="Events">41<div class="meter w70" aria-hidden="true"><\/div><\/td>/);
  assert.match(chartSvg(rhythm), /the busiest was Tue 17 Nov with 25 opens and 30 notifications/);

  assertAccessibleChart("most used apps", apps);
  assertTableShape(apps, "Most used apps", ["App", "Foreground", "Package"], 2);
  assert.match(apps, /<text class="chart-label" x="0" y="17">Chat<\/text>/);
  assert.match(apps, /<text class="chart-value" x="300" y="17">2h 0m<\/text>/);
  assert.match(apps, /<text class="chart-value" x="300" y="43">1h 30m<\/text>/);
  assert.match(apps, /<th scope="row">Chat<\/th>[\s\S]*?com\.example\.chat/);
  assert.match(chartSvg(apps), /Chat 2 hours, Video 1 hour 30 minutes/);
});

test("charts never make colour the only channel for a plotted value", () => {
  for (const [name, html] of [["screen", screen], ["rhythm", rhythm], ["apps", apps]]) {
    const svg = chartSvg(html);
    assert.match(html, /<table class="chart-data table-cards">/, `${name}: numbers exist outside the drawing`);
    assert.doesNotMatch(svg, /(?:fill|stroke)="#[0-9a-f]{3,8}"/i, `${name}: no meaning is encoded by a literal hue`);
    assert.doesNotMatch(svg, /(?:fill|stroke)="var\(--/i, `${name}: SVG paint does not rely on an invalid CSS variable`);
  }
  assert.match(rhythm, /<pattern id="rhythm-edge-hatch"/);
  assert.match(rhythm, /> App opens<\/span>/, "solid series is named in the HTML legend");
  assert.match(rhythm, /> Notifications<\/span>/, "hatched series is named in the HTML legend");
  assert.equal((rhythm.match(/class="chart-key-svg"[^>]*aria-hidden="true"/g) ?? []).length, 2);
});

test("empty, single-point, negative, and unsafe-label inputs render bounded safe markup", () => {
  const emptyCases = [
    dailyScreenTimeChart({ days: null }),
    rhythmChart({ days: undefined }),
    topAppsChart({ apps: null }),
  ];
  for (const html of emptyCases) {
    assert.doesNotMatch(html, /<svg|<table/);
    assert.doesNotMatch(html, /NaN|Infinity/);
  }

  const singleScreen = dailyScreenTimeChart({
    id: "single-screen",
    days: [{ date: "2026-11-19", seconds: 300, reported: true }],
  });
  assertAccessibleChart("single screen point", singleScreen);
  assertTableShape(singleScreen, "Screen time by day", ["Day", "Screen time"], 1);
  assert.match(singleScreen, /<rect class="chart-bar"[^>]*height="\d+"/);

  const singleRhythm = rhythmChart({
    id: "single-rhythm",
    days: [{ date: "2026-11-19", appOpens: -3, notifications: 2, locations: -1, screenTexts: -4, events: 2 }],
  });
  assertAccessibleChart("single rhythm point", singleRhythm);
  assertTableShape(singleRhythm, "Recorded events by day", ["Day", "App opens", "Notifications", "Locations and screen text", "Events"], 1);
  assert.match(singleRhythm, /<td data-label="App opens">0<\/td>/);
  assert.match(singleRhythm, /<td data-label="Notifications">2<\/td>/);
  assert.match(singleRhythm, /<td data-label="Locations and screen text"><span class="meta">—<\/span><\/td>/);
  assert.doesNotMatch(singleRhythm, /<td[^>]*>-\d+<\/td>|NaN|Infinity/);

  const singleApps = topAppsChart({
    id: "single-app",
    apps: [{ package: "com.example.single", label: "Single", seconds: 1 }],
  });
  assertAccessibleChart("single app point", singleApps);
  assertTableShape(singleApps, "Most used apps", ["App", "Foreground", "Package"], 1);
  assert.match(singleApps, /<text class="chart-label" x="0" y="17">Single<\/text>/);
  assert.match(singleApps, /<td data-label="Foreground"><span aria-hidden="true">0m<\/span>/);
  assert.doesNotMatch(singleApps, /NaN|Infinity/);

  const unsafe = topAppsChart({
    id: "unsafe-apps",
    caption: '<svg onload="alert(1)">Apps & "friends"',
    apps: [
      { package: "com.example.unsafe", label: '<img src=x onerror="alert(1)">', seconds: 120 },
      { package: "com.example.negative", label: "Negative", seconds: -60 },
    ],
  });
  assertAccessibleChart("unsafe-label app point", unsafe);
  assertTableShape(unsafe, "&lt;svg onload=&quot;alert(1)&quot;&gt;Apps &amp; &quot;friends&quot;", ["App", "Foreground", "Package"], 1);
  assert.doesNotMatch(unsafe, /<img\b|<svg\s+onload=/i);
  assert.match(unsafe, /&lt;img src=x onerror=&quot;alert\(1\)&quot;&gt;/);
  assert.doesNotMatch(unsafe, /Negative/);
  assert.doesNotMatch(unsafe, /NaN|Infinity/);

  const negativeOnly = dailyScreenTimeChart({
    days: [{ date: "2026-11-19", seconds: -300, reported: true }],
  });
  assert.doesNotMatch(negativeOnly, /<svg/);
  assert.match(negativeOnly, /<span aria-hidden="true">0m<\/span>/);
  assert.doesNotMatch(negativeOnly, /NaN|Infinity/);
});
