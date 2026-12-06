import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import {
  CSS,
  diaryPage,
  reportsPage,
} from "../src/views.js";
import { reportDates, parsePageParam, parseWindowDays } from "../src/lib/format.js";
import { EMBED_COOLDOWN_MS, EMBED_SEARCH_TIMEOUT_MS } from "../src/lib/embed.js";

// The UX half of W01-02, pinned where it can be seen rather than described.
//
// T31: the reports window is a URL (`?days=`), the selected tab says so with
// `aria-current`, and text on the accent fill is `--accent-fg` in every theme —
// the old literal `#fff` was 2:1 on the dark-theme accent.
//
// T33: the diary's search box is on the page even when there is nothing to
// search yet, and `?page=` is a server-rendered link, not a script.
//
// T54: one failed embedding call starts a 60-second cooldown during which a
// search answers immediately, and no call waits longer than 2.5 s for a model
// that is not going to answer.

const here = dirname(fileURLToPath(import.meta.url));
const indexSource = readFileSync(join(here, "../src/index.js"), "utf8");

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Sam's phone" };
const common = { device, family, email: "parent@example.com", csrf: "csrf" };

/** The handler body of one `app.get(...)` route, taken from the source. */
function routeHandler(path) {
  const route = indexSource.slice(indexSource.indexOf(`app.get("${path}"`));
  assert.ok(route.length > 0, `${path} should exist`);
  return route.slice(0, route.indexOf("\n});"));
}

/** Relative luminance of a `#rrggbb` colour, per WCAG 2.x. */
function luminance(hex) {
  const channels = [1, 3, 5].map((at) => parseInt(hex.slice(at, at + 2), 16) / 255);
  const [r, g, b] = channels.map((c) => (c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4));
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

/** WCAG contrast ratio between two `#rrggbb` colours. */
function contrast(a, b) {
  const [light, dark] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (light + 0.05) / (dark + 0.05);
}

test("the reports window is a link, and the chosen one says so", () => {
  const html = reportsPage({
    family,
    devices: [{ id: "device-1", nickname: "Sam's phone" }],
    totals: new Map(),
    dates: ["2026-12-05", "2026-12-04"],
    days: 30,
    email: "parent@example.com",
    csrf: "csrf",
  });

  assert.match(html, /<nav class="subnav" aria-label="Reporting window">/);
  for (const days of [7, 14, 30, 90]) {
    assert.match(html, new RegExp(`href="/f/family-1/reports\\?days=${days}"`));
  }
  assert.match(html, /href="\/f\/family-1\/reports\?days=30" aria-current="page">30 days<\/a>/);
  assert.doesNotMatch(html, /href="\/f\/family-1\/reports\?days=7" aria-current/);
  // Zero JS and no inline style: the CSP stays `default-src 'self'`.
  assert.doesNotMatch(html, /<script/i);
  assert.doesNotMatch(html, /style="/);
  assert.doesNotMatch(html, /\son(click|change|submit)=/i);
});

test("a window the page was not designed for selects the seven-day default", () => {
  const html = reportsPage({
    family,
    devices: [],
    totals: new Map(),
    dates: ["2026-12-05"],
    days: 8,
    email: "",
    csrf: "",
  });
  assert.match(html, /href="\/f\/family-1\/reports\?days=7" aria-current="page">7 days<\/a>/);
  // A bogus window still renders a page rather than a stack trace.
  assert.match(html, /No phones are connected yet/);
});

test("late evening in the Pacific is the newest column, not tomorrow in UTC", () => {
  // 07:30Z on Dec 6 is 23:30 PST on Dec 5 — the window in which the old axis
  // asked for a day the phone had not lived through yet.
  const now = new Date("2026-12-06T07:30:00Z");
  const dates = reportDates(7, "America/Los_Angeles", now);
  assert.equal(dates[0], "2026-12-05");

  const html = reportsPage({
    family,
    devices: [{ id: "device-1", nickname: "Sam's phone" }],
    totals: new Map([["device-1", { "2026-12-05": 8100 }]]),
    dates,
    days: 7,
    email: "",
    csrf: "",
  });
  assert.match(html, /<th scope="col">12-05<\/th>/);
  assert.doesNotMatch(html, /<th scope="col">12-06<\/th>/);
  assert.match(html, /<td data-label="2026-12-05">2h 15m<\/td>/);
});

test("the reports route takes its window from the URL", () => {
  const handler = routeHandler("/f/:familyId/reports");
  assert.match(handler, /const days = parseWindowDays\(c\.req\.query\("days"\)\);/);
  assert.match(handler, /reportDates\(days, familyTimezone\(devices\)\)/);
  assert.match(handler, /reportsPage\(\{[^}]*\bdays\b/);
});

test("the diary search box is on the page before anything has been searched for", () => {
  const html = diaryPage({ ...common, entries: [], activity: [] });

  assert.match(html, /<h2>Search<\/h2>/);
  assert.match(html, /<form method="get" action="\/f\/family-1\/devices\/device-1\/diary" class="row row-search">/);
  assert.match(html, /<input name="q" value=""[^>]*>/);
  // An empty diary still explains itself, and still offers the search box.
  assert.match(html, /No diary entries yet/);
});

test("a search that matched nothing keeps the box, the words, and the explanation", () => {
  const html = diaryPage({
    ...common,
    entries: [],
    activity: [],
    search: { q: "unicorn", results: [], total: 0, described: "“unicorn”", page: 1, pageSize: 25 },
  });

  assert.match(html, /<input name="q" value="unicorn"/);
  assert.match(html, /No matches\./);
  assert.doesNotMatch(html, /aria-label="Search results pages"/);
});

test("search results page through a URL, carrying the query with them", () => {
  const results = Array.from({ length: 25 }, (_, i) => ({
    observed_at: "2026-12-05T18:00:00Z",
    label: "Chat",
    title: `message ${i}`,
  }));
  const html = diaryPage({
    ...common,
    entries: [],
    activity: [],
    search: { q: "mum & dad", results, total: 60, page: 2, pageSize: 25 },
  });

  assert.match(html, /showing 26–50 of 60 matches|60 matches, showing 26–50/);
  assert.match(html, /aria-label="Search results pages"/);
  assert.match(html, /rel="prev" href="\/f\/family-1\/devices\/device-1\/diary\?q=mum\+%26\+dad"/);
  assert.match(html, /rel="next" href="\/f\/family-1\/devices\/device-1\/diary\?q=mum\+%26\+dad&amp;page=3"/);
  // The entries below are not paged while the results are: one list, one page.
  assert.doesNotMatch(html, /aria-label="Diary pages"/);
});

test("the first page of results offers no way back", () => {
  const html = diaryPage({
    ...common,
    entries: [],
    activity: [],
    search: {
      q: "school",
      results: [{ observed_at: "2026-12-05T18:00:00Z", label: "Chat", title: "one" }],
      total: 1,
      page: 1,
      pageSize: 25,
    },
  });
  assert.match(html, /1 match, showing 1–1/);
  assert.doesNotMatch(html, /rel="prev"/);
  assert.doesNotMatch(html, /rel="next"/);
});

test("a search page past the end says so and links to the last one", () => {
  const html = diaryPage({
    ...common,
    entries: [],
    activity: [],
    search: { q: "school", results: [], total: 60, described: "“school”", page: 9, pageSize: 25 },
  });
  // "60 matches" over an empty list is true and useless.
  assert.match(html, /60 matches · this page is past the end/);
  assert.match(html, /No results on page 9/);
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary\?q=school&amp;page=3">Go to the last page<\/a>/);
  assert.match(html, /<input name="q" value="school"/);
});

test("diary entries page through anchors, newest first", () => {
  const entries = [
    {
      package: "com.example.chat",
      category: "msg",
      group_key: null,
      updates: 1,
      latest_at: "2026-12-05T18:00:00Z",
      latest: { title: "Dinner at 7" },
    },
  ];

  const second = diaryPage({ ...common, entries, activity: [], page: 2, entriesHasNext: true });
  assert.match(second, /aria-label="Diary pages"/);
  assert.match(second, /rel="prev" href="\/f\/family-1\/devices\/device-1\/diary">Newer entries<\/a>/);
  assert.match(second, /rel="next" href="\/f\/family-1\/devices\/device-1\/diary\?page=3">Older entries<\/a>/);
  assert.match(second, /Page 2/);

  const first = diaryPage({ ...common, entries, activity: [], page: 1, entriesHasNext: false });
  assert.doesNotMatch(first, /aria-label="Diary pages"/);
  assert.doesNotMatch(first, /<script/i);
  assert.doesNotMatch(first, /style="/);
});

test("a page past the end is not reported as an empty diary", () => {
  const html = diaryPage({ ...common, entries: [], activity: [], page: 5 });
  assert.match(html, /That page has no entries/);
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary">Go to the first page<\/a>/);
  assert.doesNotMatch(html, /No diary entries yet/);

  // A page number that is not one still renders the first page.
  const nonsense = diaryPage({ ...common, entries: [], activity: [], page: "abc" });
  assert.match(nonsense, /No diary entries yet/);
});

test("the diary route pages on the server, with a bounded fetch", () => {
  const handler = routeHandler("/f/:familyId/devices/:deviceId/diary");
  assert.match(handler, /const page = parsePageParam\(c\.req\.query\("page"\)\);/);
  assert.match(handler, /offset: \(page - 1\) \* DIARY_PAGE_SIZE/);
  assert.match(handler, /Math\.min\(entriesPage \* DIARY_PAGE_SIZE \+ 1, DIARY_PAGE_MAX_ROWS\)/);
  assert.match(handler, /entriesHasNext:/);
  // Paging is a link, not a callback: no client-side fetch or script in the route.
  assert.doesNotMatch(handler, /\bfetch\(/);
  assert.doesNotMatch(handler, /<script/i);

  // rpc_notification_digest_v1 raises on `p_limit > 500`, so a fetch ceiling above
  // that turns `?page=999` into a 500 rather than an empty page.
  const cap = Number(indexSource.match(/const DIARY_PAGE_MAX_ROWS = (\d+);/)?.[1]);
  assert.ok(cap > 0 && cap <= 500, `digest fetch ceiling is ${cap}, above the RPC's 500`);
});

test("both URL parsers the new links depend on fail closed", () => {
  assert.equal(parseWindowDays("30"), 30);
  assert.equal(parseWindowDays("soon"), 7);
  assert.equal(parsePageParam("3"), 3);
  assert.equal(parsePageParam("0"), 1);
  assert.equal(parsePageParam("-2"), 1);
});

test("the accent fill carries text it can be read against, in every theme", () => {
  // Every block that declares --accent must declare what sits on it: a literal
  // white was 2:1 on the pale dark-theme green and 5.9:1 on the light one.
  const blocks = CSS.split("}").filter((block) => block.includes("--accent:"));
  assert.ok(blocks.length >= 5, `expected five theme blocks, saw ${blocks.length}`);
  for (const block of blocks) assert.match(block, /--accent-fg:/);
  assert.doesNotMatch(CSS, /color: #fff/);

  // 4.5:1 is WCAG AA for the size the portal sets buttons at.
  assert.ok(contrast("#ffffff", "#2f6f5e") >= 4.5, "light-theme button text");
  assert.ok(contrast("#0b1f19", "#7fc3ac") >= 4.5, "dark-theme button text");
  assert.ok(contrast("#0b1f19", "#8fd4bb") >= 4.5, "OLED button text");
});

/** Run `fn` against a model endpoint of this process's making. */
async function withModelServer(handler, fn) {
  const server = createServer(handler);
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  process.env.PD_EMBED_URL = `http://127.0.0.1:${port}`;
  try {
    return await fn(`http://127.0.0.1:${port}`);
  } finally {
    server.closeAllConnections?.();
    await new Promise((resolve) => server.close(resolve));
    delete process.env.PD_EMBED_URL;
  }
}

test("one failed call cools semantic search down for a minute", async () => {
  await withModelServer(
    (_req, res) => {
      res.statusCode = 500;
      res.end("model is loading");
    },
    async (url) => {
      // A fresh module instance, because the endpoint is read once at import.
      const model = await import(`../src/lib/embed.js?failure=${Date.now()}`);
      assert.equal(model.embedSettings.url, url);
      assert.equal(model.EMBED_SEARCH_TIMEOUT_MS, EMBED_SEARCH_TIMEOUT_MS);
      assert.ok(EMBED_SEARCH_TIMEOUT_MS <= 2500);

      assert.equal(await model.embed("school assignment"), null);

      const backoff = model.embedderBackoff();
      assert.equal(backoff.cooling, true);
      assert.ok(backoff.remainingMs > 0);
      assert.ok(backoff.remainingMs <= EMBED_COOLDOWN_MS);
      assert.equal(EMBED_COOLDOWN_MS, 60_000);

      // The point of the cooldown: the next search pays nothing at all.
      const started = performance.now();
      assert.equal(await model.embed("school assignment"), null);
      const elapsed = performance.now() - started;
      assert.ok(elapsed < 5, `a cooled-down call took ${elapsed.toFixed(1)} ms`);

      // Batches share the cooldown, and a probe answers "no" without one.
      assert.equal(await model.embedTexts(["another"]), null);
      assert.equal(await model.embedderAvailable(), false);

      // It is a window, not a switch: one millisecond after it ends, a call is
      // allowed again.
      assert.equal(model.embedderBackoff(backoff.failedUntil + 1).cooling, false);
    },
  );
});

test("a model that never answers is abandoned inside the interactive budget", async () => {
  await withModelServer(
    () => {
      /* accepted, never answered: exactly what a stopped model looks like */
    },
    async () => {
      const model = await import(`../src/lib/embed.js?hang=${Date.now()}`);
      const started = performance.now();
      assert.equal(await model.embed("dinner at 7"), null);
      const elapsed = performance.now() - started;

      assert.ok(elapsed >= EMBED_SEARCH_TIMEOUT_MS - 200, `gave up early after ${elapsed.toFixed(0)} ms`);
      assert.ok(
        elapsed <= EMBED_SEARCH_TIMEOUT_MS + 500,
        `waited ${elapsed.toFixed(0)} ms for a model that never answered`,
      );
      assert.equal(model.embedderBackoff().cooling, true);
    },
  );
});
