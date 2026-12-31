import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { diaryPage } from "../src/views.js";
import { parseQuery, zeroResultRecovery } from "../src/lib/search.js";
import { bundle, route as routeSource } from "./source-bundle.mjs";

// W02-11, part three: a search that matched nothing offers the next question.
//
// "No matches." was true and was a dead end: the parent's next move was to retype
// the query with one word fewer, which is guessing. The offers below do the
// guessing out loud, as plain links — the same words without the filters that were
// narrowing them, one word of a two-word query on its own, the words instead of
// `mode:semantic`, and always the whole diary — and they are built by the same
// `pageHref()` the pager uses, so a recovery link and a page link cannot encode a
// query two different ways.

const here = dirname(fileURLToPath(import.meta.url));
const indexSource = bundle();

const installed = [
  { package: "com.signal.messenger", label: "Signal Messenger" },
  { package: "com.example.chat", label: "Chat" },
  { package: "com.signalapp", label: "Signal" },
];

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Sam's phone" };
const common = { device, family, email: "parent@example.com", csrf: "csrf", entries: [] };

/** A diary page whose search matched nothing, shaped the way the route builds it. */
function emptySearch(extra = {}) {
  return { q: "homework notfoundword", results: [], total: 0, page: 1, pageSize: 25, ...extra };
}

test("a plain word offers the whole diary, and nothing invented", () => {
  const parsed = parseQuery("unicorn", installed);
  const offers = zeroResultRecovery("unicorn", parsed);

  assert.deepEqual(offers, [{ label: "Show every diary entry", q: "" }]);
});

test("two required words offer each one on its own", () => {
  const parsed = parseQuery("homework notfoundword", installed);
  const offers = zeroResultRecovery("homework notfoundword", parsed);

  assert.deepEqual(offers, [
    { label: "Search for “homework” on its own", q: "homework" },
    { label: "Search for “notfoundword” on its own", q: "notfoundword" },
    { label: "Show every diary entry", q: "" },
  ]);
});

test("a filter that narrowed the search is offered as the thing to drop", () => {
  const parsed = parseQuery("in:chat homework", installed);
  const offers = zeroResultRecovery("in:chat homework", parsed);

  assert.deepEqual(offers, [
    { label: "Search for “homework” without the filters", q: "homework" },
    { label: "Show every diary entry", q: "" },
  ]);
});

test("a mode that found nothing is offered as words instead of meaning", () => {
  const parsed = parseQuery("mode:semantic in:chat homework", installed);
  const offers = zeroResultRecovery("mode:semantic in:chat homework", parsed);

  assert.deepEqual(offers, [
    { label: "Search for “homework” without the filters", q: "homework" },
    { label: "Search by words instead of meaning", q: "in:chat homework" },
    { label: "Show every diary entry", q: "" },
  ]);
});

test("a degraded semantic search does not offer to search by words again", () => {
  // The route already fell back to words and says so in a notice; offering the
  // same search as though it were different would be a link that changes nothing.
  const raw = "mode:semantic homework";
  const parsed = parseQuery(raw, installed);
  const offers = zeroResultRecovery(raw, parsed, { degraded: true });

  assert.deepEqual(offers, [{ label: "Show every diary entry", q: "" }]);
});

test("no offer is made twice, and the diary is always the last one", () => {
  // "homework" appears as the words without filters, as a single word, and again
  // as the query without its mode; one link is enough.
  const raw = "mode:semantic homework notfoundword";
  const parsed = parseQuery(raw, installed);
  const offers = zeroResultRecovery(raw, parsed);
  const queries = offers.map((offer) => offer.q);

  assert.equal(new Set(queries).size, queries.length);
  assert.equal(offers.at(-1).q, "");
  assert.ok(offers.length <= 4);
});

test("the zero-result page turns the offers into links the pager would build", () => {
  const parsed = parseQuery("homework notfoundword", installed);
  const html = diaryPage({
    ...common,
    search: emptySearch({
      q: "homework notfoundword",
      described: "“homework notfoundword”",
      recovery: zeroResultRecovery("homework notfoundword", parsed),
    }),
  });

  assert.match(html, /<p class="meta">No matches\. Searched “homework notfoundword”\.<\/p>/);
  assert.match(html, /<div class="notice"><strong>Try a smaller search\.<\/strong> /);
  assert.match(
    html,
    /<a href="\/f\/family-1\/devices\/device-1\/diary\?q=homework">Search for “homework” on its own<\/a>/,
  );
  assert.match(html, /<a href="\/f\/family-1\/devices\/device-1\/diary">Show every diary entry<\/a>/);
  // One sentence, not a stack of links: the alternatives are joined with "or".
  assert.match(html, /on its own<\/a>, <a [^>]*>Search for “notfoundword” on its own<\/a> or <a /);
  assert.doesNotMatch(html, /<script/i);
});

test("the zero-result empty state is a status and exposes the clear-search recovery", () => {
  const html = diaryPage({
    ...common,
    search: emptySearch({
      q: "unicorn",
      recovery: [{ label: "Show every diary entry", q: "" }],
    }),
  });

  assert.match(html, /<div class="empty" role="status">/);
  assert.match(html, /<a href="\/f\/family-1\/devices\/device-1\/diary">Show every diary entry<\/a>/);
});

test("zero matches never render a stale result row", () => {
  const html = diaryPage({
    ...common,
    search: emptySearch({
      q: "unicorn",
      results: [{ observed_at: "2026-12-05T18:00:00Z", label: "Stale search result", title: "legacy-search-row" }],
      total: 0,
      recovery: [],
    }),
  });

  assert.match(html, /No matches\./);
  assert.doesNotMatch(html, /Stale search result|legacy-search-row/);
  assert.doesNotMatch(html, /<ul class="timeline">/);
});

test("clearing the query restores the populated diary without stale empty-state copy", () => {
  const html = diaryPage({
    ...common,
    entries: [{
      package: "com.example.chat",
      latest: { title: "Dinner", text: "At seven", channel_id: "family" },
      latest_at: "2026-12-05T18:00:00Z",
    }],
    search: null,
  });

  assert.match(html, /<input name="q" value=""/);
  assert.match(html, /<h2>Dinner<\/h2>/);
  assert.doesNotMatch(html, /No matches\.|Try a smaller search\.|Stale result/);
});

test("a recovery link encodes its query the way the search box does", () => {
  const html = diaryPage({
    ...common,
    search: emptySearch({
      q: "homework &notes",
      recovery: [{ label: "Search for “&notes” on its own", q: "&notes" }],
    }),
  });

  // URLSearchParams spell the space "+" and the punctuation %-escaped: an `&` in a
  // query must never reach the next request as a parameter separator.
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary\?q=%26notes"/);
  assert.doesNotMatch(html, /\?q=&notes/);
});

test("a label that contains markup is escaped, not trusted", () => {
  const html = diaryPage({
    ...common,
    search: emptySearch({
      recovery: [{ label: 'A <b> & "c"', q: "x" }],
    }),
  });

  assert.match(html, />A &lt;b&gt; &amp; &quot;c&quot;<\/a>/);
  assert.doesNotMatch(html, /<b>/);
});

test("a search with matches, or a page past the end, gets no recovery notice", () => {
  const withMatches = diaryPage({
    ...common,
    search: emptySearch({
      total: 3,
      results: [{ observed_at: "2026-12-05T18:00:00Z", label: "Chat", title: "third" }],
      recovery: [{ label: "Show every diary entry", q: "" }],
    }),
  });
  assert.doesNotMatch(withMatches, /Try a smaller search/);

  const pastEnd = diaryPage({
    ...common,
    search: emptySearch({ total: 60, page: 4, recovery: [{ label: "Show every diary entry", q: "" }] }),
  });
  assert.match(pastEnd, /No results on page 4/);
  assert.doesNotMatch(pastEnd, /Try a smaller search/);
});

test("a caller that passes no recovery still renders a plain zero-result page", () => {
  const html = diaryPage({ ...common, search: emptySearch({ q: "unicorn" }) });

  assert.match(html, /No matches\./);
  assert.doesNotMatch(html, /Try a smaller search/);
});

test("a page link carries the whole query, quotes and ampersands included", () => {
  const results = Array.from({ length: 25 }, (_, i) => ({
    observed_at: "2026-12-05T18:00:00Z",
    label: "Chat",
    title: `message ${i}`,
  }));
  const html = diaryPage({
    ...common,
    search: { q: 'in:Signal & "Parent"', results, total: 60, page: 2, pageSize: 25 },
  });

  // The filter state is the query: a chip cannot survive a page change unless the
  // link carries it verbatim, and the pager builds it with the same pageHref() the
  // recovery links use. Page 1 is the bare query — pageHref() omits a default.
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary\?q=in%3ASignal\+%26\+%22Parent%22"/);
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary\?q=in%3ASignal\+%26\+%22Parent%22&amp;page=3"/);
  assert.match(html, /60 matches, showing 26–50/);
});

test("the diary route hands the view the recovery offers for its own query", () => {
  // index.js starts a server at import time, so it is read rather than imported —
  // the same pattern the other route tests use for it.
  const route = routeSource("/f/:familyId/devices/:deviceId/diary");
  const handler = route.slice(0, route.indexOf("\n});"));

  assert.match(handler, /zeroResultRecovery\(rawQuery, parsed, \{ degraded \}\)/);
  assert.match(handler, /recovery:/);
});
