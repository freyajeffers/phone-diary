import assert from "node:assert/strict";
import test from "node:test";

import { CSS, diaryPage } from "../src/views.js";
import { parseQuery } from "../src/lib/search.js";

// W02-31, part two: the diary says which clock it is on, the search is a landmark, every
// filter can be taken off with one press, and a screen capture reads as a quotation.
//
// What was missing, and why each one mattered:
//
//   * The page never said which time zone its "yesterday" belonged to. A parent in
//     another zone reading a phone's day had no way to tell whether the times were the
//     server's, theirs, or the child's.
//   * The search was an unlabelled form in the middle of a long timeline. A screen
//     reader user had no landmark to jump to, and no way to see which filters were
//     narrowing the search without parsing the sentence above the results.
//   * A screen capture was a bare `<blockquote>` with the browser's default indent: it
//     read as part of the diary's own voice, which is exactly what it is not.

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Sam's phone" };
const common = { device, family, email: "parent@example.com", csrf: "csrf", entries: [] };

/** The part of the stylesheet inside one cascade layer. */
function layer(name) {
  const start = CSS.indexOf(`@layer ${name} {`);
  assert.ok(start >= 0, `${name} should be a layer`);
  const next = CSS.indexOf("\n@layer ", start + 1);
  return CSS.slice(start, next === -1 ? CSS.length : next);
}

test("the search is a landmark with a name, and the box is still a plain GET form", () => {
  const html = diaryPage({ ...common, activity: [] });

  assert.match(html, /<section class="diary-search" role="search" aria-label="Search this diary">/);
  assert.match(html, /<h2>Search<\/h2>/);
  assert.match(
    html,
    /<form method="get" action="\/f\/family-1\/devices\/device-1\/diary" class="row row-search">/,
  );
  assert.match(html, /<input name="q" value=""/);
  // The section closes after the pager, so the results belong to the search landmark.
  assert.match(html, /<\/section>/);
  // Nothing here needs a script, and the CSP has no room for an inline handler.
  assert.doesNotMatch(html, /<script/i);
  assert.doesNotMatch(html, /\son(click|change|submit)=/i);
  assert.doesNotMatch(html, /style="/);
});

test("the diary names the phone's time zone instead of leaving it to be inferred", () => {
  const html = diaryPage({ ...common, activity: [], timeZone: "America/Los_Angeles" });

  assert.match(html, /<p class="meta diary-zone"><span class="pill">America\/Los_Angeles<\/span>/);
  assert.match(html, /Times and days are the phone's own, not this server's\./);
});

test("a page with no zone still says UTC rather than saying nothing", () => {
  const html = diaryPage({ ...common, activity: [] });
  assert.match(html, /<span class="pill">UTC<\/span>/);
});

test("a zone name is escaped like every other value on the page", () => {
  const html = diaryPage({ ...common, activity: [], timeZone: "<script>alert(1)</script>" });
  assert.doesNotMatch(html, /<script>alert/);
  assert.match(html, /&lt;script&gt;alert\(1\)&lt;\/script&gt;/);
});

test("every narrowing filter is a chip whose link drops exactly that filter", () => {
  const raw = 'in:"Chat App" dinner today';
  const parsed = parseQuery(raw, [{ package: "com.example.chatapp", label: "Chat App" }]);
  const html = diaryPage({
    ...common,
    activity: [],
    search: { q: raw, results: [], total: 0, described: "“dinner” · in Chat App", filters: parsed.filters },
  });

  assert.match(html, /<ul class="filter-chips" aria-label="Filters narrowing this search">/);
  // The app filter's chip removes only the app filter: the words and the day stay.
  assert.match(
    html,
    /<a class="filter-chip" href="\/f\/family-1\/devices\/device-1\/diary\?q=dinner\+today" aria-label="Remove filter: in Chat App">in Chat App<span class="filter-chip-x" aria-hidden="true">×<\/span><\/a>/,
  );
  // And the day's chip keeps the app filter, quotes and all.
  assert.match(html, /aria-label="Remove filter: today"/);
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary\?q=in%3A%22Chat\+App%22\+dinner"/);
});

test("a search with no filters has no chip row at all", () => {
  const html = diaryPage({
    ...common,
    activity: [],
    search: { q: "dinner", results: [], total: 0, described: "“dinner”", filters: [] },
  });
  assert.doesNotMatch(html, /class="filter-chips"/);
  assert.doesNotMatch(html, /class="filter-chip"/);
});

test("a filter label is a word a parent typed, and it is escaped", () => {
  const raw = 'in:"<b>"';
  const parsed = parseQuery(raw, [{ package: "com.example.b", label: "<b>" }]);
  const html = diaryPage({
    ...common,
    activity: [],
    search: { q: raw, results: [], total: 0, described: "", filters: parsed.filters },
  });

  assert.match(html, /aria-label="Remove filter: in &lt;b&gt;"/);
  assert.doesNotMatch(html, /<b>/);
});

test("the chip row is styled at the 44px target floor, in the components layer", () => {
  const components = layer("components");
  assert.match(components, /\.filter-chip \{[^}]*min-height: 44px/);
  assert.match(components, /\.filter-chips \{[^}]*list-style: none/);
  assert.match(components, /\.filter-chip-x \{[^}]*color: var\(--muted\)/);
});

test("a screen capture is a quotation with a rule down its side", () => {
  const html = diaryPage({
    ...common,
    activity: [
      {
        event_type: "SCREEN_TEXT",
        package: "com.example.chat",
        label: "Chat",
        observed_at: "2026-12-05T18:00:00Z",
        text: "Dinner at seven <not markup>",
      },
    ],
  });

  assert.match(html, /<blockquote class="screen-text">Dinner at seven &lt;not markup&gt;<\/blockquote>/);
  const components = layer("components");
  const rule = components.match(/\.timeline blockquote \{([^}]*)\}/);
  assert.ok(rule, "the capture's blockquote should have a rule of its own");
  assert.match(rule[1], /border-inline-start: 3px solid var\(--accent\)/);
  assert.match(rule[1], /background: var\(--sunken\)/);
  assert.match(rule[1], /overflow-wrap: anywhere/);
  // A long capture scrolls on screen, and prints whole: paper has no scroll box.
  assert.match(components, /@media screen \{[^}]*\.timeline blockquote \{ max-height: 14rem; overflow: auto; \}/);
  assert.match(layer("overrides"), /@media print \{[^@]*\.timeline blockquote \{ background: #fff; border-inline-start-color: #000; \}/);
});

test("a capture shows its length too, in the same row", () => {
  const html = diaryPage({
    ...common,
    activity: [
      {
        event_type: "SCREEN_TEXT",
        label: "Chat",
        observed_at: "2026-12-05T18:00:00Z",
        text: "Dinner at seven",
        duration_seconds: 3900,
      },
    ],
  });

  assert.match(html, /<span aria-hidden="true">1h 5m<\/span>/);
  assert.match(html, /<span class="sr-only">1 hour 5 minutes<\/span>/);
  assert.match(html, /<blockquote class="screen-text">Dinner at seven<\/blockquote>/);
});
