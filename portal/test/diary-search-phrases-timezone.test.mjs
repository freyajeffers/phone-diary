import assert from "node:assert/strict";
import test from "node:test";

import {
  describeQuery,
  parseQuery,
  tokenizeQuery,
  zeroResultRecovery,
} from "../src/lib/search.js";

// W02-31, part one: a quoted phrase is one thing, and a day is a day in the phone's zone.
//
// Two defects shared one cause — the query was split on whitespace and every date was
// read in whatever zone the server ran in:
//
//   * `"school run"` became the two words `"school` and `run"`, so an app whose label has
//     a space in it could not be filtered at all (`in:"Chat App"`), and the summary
//     showed the quote characters back at the parent as though they were letters.
//   * `on:2026-12-01` was midnight on the *server's* clock, and the summary printed the
//     UTC date of the midnight it built — which is the day before for every zone east of
//     Greenwich. A Tokyo parent who asked for one day was told about two.
//
// The windows are local midnights now, and a calendar day is allowed to be 23 or 25
// hours long: adding 24 hours across a clock change starts — or ends — an hour into the
// wrong day, which silently includes an hour of a child's evening.

const installed = [
  { package: "com.example.chat", label: "Chat" },
  { package: "com.example.chatapp", label: "Chat App" },
  { package: "com.signal.messenger", label: "Signal Messenger" },
];

test("a quoted phrase is one token, with its quotes peeled off the value", () => {
  assert.deepEqual(tokenizeQuery('"school run" homework'), [
    { text: '"school run"', value: "school run", quoted: true },
    { text: "homework", value: "homework", quoted: false },
  ]);
});

test("a quote may open after a facet prefix, which is how a label with a space is typed", () => {
  assert.deepEqual(tokenizeQuery('in:"Chat App"'), [
    { text: 'in:"Chat App"', value: "in:Chat App", quoted: true },
  ]);
});

test("an apostrophe inside a word is an apostrophe, not a phrase that swallows the line", () => {
  // The negative control for the single-quote rule: `Sam's` used to open a phrase and
  // every word after it became part of one token.
  assert.deepEqual(tokenizeQuery("Sam's homework"), [
    { text: "Sam's", value: "Sam's", quoted: false },
    { text: "homework", value: "homework", quoted: false },
  ]);
  assert.deepEqual(tokenizeQuery("'school run'"), [
    { text: "'school run'", value: "school run", quoted: true },
  ]);
});

test("an unterminated quote is read to the end of the line rather than refused", () => {
  const parsed = parseQuery('"school run', installed, "UTC");
  assert.deepEqual(parsed.terms, ["school run"]);
});

test("in: resolves a quoted label, and says the label back with its space", () => {
  const parsed = parseQuery('in:"Chat App" dinner', installed);

  assert.equal(parsed.package, "com.example.chatapp");
  assert.equal(parsed.packageLabel, "Chat App");
  assert.deepEqual(parsed.resolved, { "Chat App": "Chat App" });
  assert.deepEqual(parsed.terms, ["dinner"]);
  assert.equal(describeQuery(parsed), "“dinner” · in Chat App");
});

test("a quoted phrase is searched as one term and described as one phrase", () => {
  const parsed = parseQuery('"school run"', installed);

  assert.deepEqual(parsed.terms, ["school run"]);
  assert.equal(describeQuery(parsed), "“school run”");
  // Quotes are punctuation to the box, not letters in the search.
  assert.doesNotMatch(describeQuery(parsed), /"school/);
});

test("a phrase and a word are described as two things, not one long phrase", () => {
  const parsed = parseQuery('"school run" homework', installed);
  assert.equal(describeQuery(parsed), "“school run” homework");
});

test("quoting makes the words literal, so a quoted last week is not a date window", () => {
  const literal = parseQuery('"last week"', installed);
  assert.equal(literal.from, null);
  assert.equal(literal.to, null);
  assert.deepEqual(literal.terms, ["last week"]);

  // And without the quotes it is still the window it has always been.
  const window = parseQuery("last week", installed, "UTC", new Date("2026-12-06T12:00:00Z"));
  assert.deepEqual(window.terms, []);
  assert.equal(window.from.toISOString(), "2026-11-29T00:00:00.000Z");
  assert.equal(window.to.toISOString(), "2026-12-07T00:00:00.000Z");
});

test("a quoted phrase can be negated, and is removed as one chip", () => {
  const parsed = parseQuery('-"school run" homework', installed);
  assert.deepEqual(parsed.negate, ["school run"]);
  assert.deepEqual(parsed.terms, ["homework"]);
  assert.deepEqual(parsed.filters, [
    { token: '-"school run"', label: "not school run", q: "homework" },
  ]);
});

test("on: is the phone's calendar day, whichever zone the server runs in", () => {
  const pacific = parseQuery("on:2026-12-01", installed, "America/Los_Angeles");
  assert.equal(pacific.from.toISOString(), "2026-12-01T08:00:00.000Z");
  assert.equal(pacific.to.toISOString(), "2026-12-02T08:00:00.000Z");

  const tokyo = parseQuery("on:2026-12-01", installed, "Asia/Tokyo");
  assert.equal(tokyo.from.toISOString(), "2026-11-30T15:00:00.000Z");
  assert.equal(tokyo.to.toISOString(), "2026-12-01T15:00:00.000Z");
  // The old summary printed the UTC date of that local midnight: 2026-11-30.
  assert.equal(describeQuery(tokyo), "from 2026-12-01 · to 2026-12-01");
});

test("after: and before: are local midnights too, and read back in the same zone", () => {
  const parsed = parseQuery("after:2026-12-01 before:2026-12-03", installed, "Asia/Tokyo");

  assert.equal(parsed.from.toISOString(), "2026-11-30T15:00:00.000Z");
  assert.equal(parsed.to.toISOString(), "2026-12-02T15:00:00.000Z");
  assert.equal(describeQuery(parsed), "from 2026-12-01 · to 2026-12-02");
});

test("a date the calendar does not have is unknown, not silently rolled into March", () => {
  const parsed = parseQuery("on:2026-02-30", installed, "UTC");
  assert.equal(parsed.from, null);
  assert.deepEqual(parsed.unknown, ["on:2026-02-30"]);

  const prose = parseQuery("on:tomorrow", installed, "UTC");
  assert.equal(prose.from, null);
  assert.deepEqual(prose.unknown, ["on:tomorrow"]);
});

test("yesterday is 25 hours long on the day the clocks go back", () => {
  // 2026-11-01 in America/Los_Angeles: 00:00 PDT to 00:00 PST is twenty-five hours.
  const now = new Date("2026-11-02T20:00:00Z"); // Nov 2, 12:00 PST
  const parsed = parseQuery("yesterday", installed, "America/Los_Angeles", now);

  assert.equal(parsed.from.toISOString(), "2026-11-01T07:00:00.000Z");
  assert.equal(parsed.to.toISOString(), "2026-11-02T08:00:00.000Z");
  assert.equal(parsed.to - parsed.from, 25 * 60 * 60 * 1000);
});

test("today is 23 hours long on the day the clocks go forward", () => {
  // 2026-03-08 in America/Los_Angeles: 00:00 PST to 00:00 PDT is twenty-three hours.
  const now = new Date("2026-03-08T20:00:00Z"); // Mar 8, 13:00 PDT
  const parsed = parseQuery("today", installed, "America/Los_Angeles", now);

  assert.equal(parsed.from.toISOString(), "2026-03-08T08:00:00.000Z");
  assert.equal(parsed.to.toISOString(), "2026-03-09T07:00:00.000Z");
  assert.equal(parsed.to - parsed.from, 23 * 60 * 60 * 1000);
});

test("last week is seven calendar days ending at tonight's midnight", () => {
  const now = new Date("2026-12-06T20:00:00Z"); // Dec 6, 12:00 PST
  const parsed = parseQuery("last week", installed, "America/Los_Angeles", now);

  assert.equal(parsed.from.toISOString(), "2026-11-29T08:00:00.000Z");
  assert.equal(parsed.to.toISOString(), "2026-12-07T08:00:00.000Z");
});

test("every narrowing filter becomes a chip that removes exactly itself", () => {
  const parsed = parseQuery('in:"Chat App" dinner today', installed);

  assert.deepEqual(parsed.filters, [
    { token: 'in:"Chat App"', label: "in Chat App", q: "dinner today" },
    { token: "today", label: "today", q: 'in:"Chat App" dinner' },
  ]);
});

test("a two-word date filter is removed as the two words it was spelled with", () => {
  const parsed = parseQuery("last week in:chat", installed);

  assert.deepEqual(parsed.filters, [
    { token: "last week", label: "last week", q: "in:chat" },
    { token: "in:chat", label: "in Chat", q: "last week" },
  ]);
});

test("a chip names the word that was typed, not the constant it expanded to", () => {
  const parsed = parseQuery("type:notification channel:messages has:text mode:semantic", installed);

  assert.deepEqual(parsed.filters.map((chip) => chip.label), [
    "type notification",
    "channel messages",
    "with text",
    "mode semantic",
  ]);
  assert.deepEqual(parsed.filters.at(-1), {
    token: "mode:semantic",
    label: "mode semantic",
    q: "type:notification channel:messages has:text",
  });
});

test("nothing that narrowed nothing earns a chip", () => {
  // Words are already in the box; `mode:all` is the default; an app that does not exist
  // is warned about rather than offered as a filter that would do something.
  assert.deepEqual(parseQuery("homework", installed).filters, []);
  assert.deepEqual(parseQuery("mode:all homework", installed).filters, []);
  assert.deepEqual(parseQuery("in:nosuchapp homework", installed).filters, []);
});

test("two identical filters are two chips, and removing one keeps the other", () => {
  const parsed = parseQuery("in:chat in:chat", installed);

  assert.deepEqual(parsed.filters, [
    { token: "in:chat", label: "in Chat", q: "in:chat" },
    { token: "in:chat", label: "in Chat", q: "in:chat" },
  ]);
});

test("a phrase offered back by the recovery links keeps its quotes", () => {
  const raw = '"school run" in:chat';
  const parsed = parseQuery(raw, installed);
  const offers = zeroResultRecovery(raw, parsed);

  assert.deepEqual(offers[0], {
    label: "Search for “school run” without the filters",
    q: '"school run"',
  });
});
