import assert from "node:assert/strict";
import test from "node:test";

import { CSS, diaryPage } from "../src/views.js";
import { resolveEventType } from "../src/lib/search.js";
import { pageHref, typeChips } from "../src/lib/diary-view.js";

// KB-FILTER-01: the diary's one-click type filters. A chip is a URL — the row
// renders on the server, marks the filter the request already carries with
// aria-current, and every navigation is a plain GET link. Nothing here needs
// a script, so the diary stays fully usable with JavaScript disabled.

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Sam's phone" };
const common = { device, family, email: "parent@example.com", csrf: "csrf", entries: [], activity: [] };
const diaryPath = "/f/family-1/devices/device-1/diary";

/** Escape a literal string for use inside a RegExp, matching what assert.match sees. */
function escapeRegExp(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

test("the chip row offers the eight words, each linking to the current URL plus its type", () => {
  const html = diaryPage({ ...common });

  assert.match(html, /<ul class="type-chips" aria-label="Filter by event type">/);
  const expected = [
    ["All", ""],
    ["Apps", "app"],
    ["Calls", "calls"],
    ["Messages", "sms"],
    ["Screen Text", "SCREEN_TEXT"],
    ["Location", "location"],
    ["Files", "file"],
    ["Snapshots", "snapshot"],
  ];
  for (const [label, token] of expected) {
    const href = token ? `${diaryPath}?type=${token}` : diaryPath;
    // Compare against the escaped regex source, not a hand-rolled escape: the
    // path carries / and ? and a manual replace misses the backslash case.
    assert.match(
      html,
      new RegExp(`<a class="type-chip" href="${escapeRegExp(href)}">${label}</a>`),
      `${label} links to ${href}`,
    );
  }
  // Exactly the eight entries when nothing is active: no ninth pill, no "Clear filter".
  assert.equal([...html.matchAll(/<a class="type-chip(?: active)?" href=/g)].length, 8);
  assert.doesNotMatch(html, /Clear filter/);
});

test("every chip token resolves through TYPE_ALIASES — no invented values", () => {
  for (const { token } of [
    { token: "app" },
    { token: "calls" },
    { token: "sms" },
    { token: "SCREEN_TEXT" },
    { token: "location" },
    { token: "file" },
    { token: "snapshot" },
  ]) {
    const spec = resolveEventType(token);
    assert.ok(spec, `${token} should resolve`);
    assert.ok(Array.isArray(spec.types) && spec.types.length > 0, `${token} narrows to at least one type`);
  }
  // The two SCREEN_TEXT chips differ in exactly the way the task requires.
  assert.deepEqual(resolveEventType("SCREEN_TEXT"), { types: ["SCREEN_TEXT"] });
  assert.deepEqual(resolveEventType("snapshot"), { types: ["SCREEN_TEXT"], hasSnapshot: true });
});

test("the active chip carries aria-current and the active class, whatever spelling the URL used", () => {
  for (const token of ["calls", "CALL_LOG", "call_log", " Calls "]) {
    const html = diaryPage({ ...common, type: token });
    assert.match(
      html,
      /<a class="type-chip active" aria-current="true" href="\/f\/family-1\/devices\/device-1\/diary\?type=calls">Calls<\/a>/,
      `${JSON.stringify(token)} marks the Calls chip active`,
    );
    // Exactly one chip is ever marked.
    assert.equal([...html.matchAll(/class="type-chip active"/g)].length, 1);
  }
  // Snapshots is a different filter from Screen Text, and the chips say so.
  const snapshots = diaryPage({ ...common, type: "screen_snapshot" });
  assert.match(snapshots, /aria-current="true"[^>]*>Snapshots<\/a>/);
  assert.doesNotMatch(snapshots, /aria-current="true"[^>]*>Screen Text<\/a>/);
});

test("an active filter shows a visible Clear filter link that drops only the type param", () => {
  const html = diaryPage({ ...common, type: "sms" });
  assert.match(
    html,
    /<li class="type-chip-clear"><a class="type-chip" href="\/f\/family-1\/devices\/device-1\/diary">Clear filter<span class="filter-chip-x" aria-hidden="true">×<\/span><\/a><\/li>/,
  );

  // With a search running, clearing keeps the query and loses only the type.
  const withQuery = diaryPage({
    ...common,
    type: "sms",
    search: { q: "dinner", results: [], total: 0, described: "“dinner”", filters: [] },
  });
  assert.match(withQuery, /href="\/f\/family-1\/devices\/device-1\/diary\?q=dinner">Clear filter/);
});

test("a chip press keeps the parent's search: q survives, only the type changes", () => {
  const html = diaryPage({
    ...common,
    type: "calls",
    search: { q: "in:chat dinner", results: [], total: 0, described: "in Chat, “dinner”", filters: [] },
  });
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary\?q=in%3Achat\+dinner&amp;type=sms">Messages/);
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary\?q=in%3Achat\+dinner&amp;type=snapshot">Snapshots/);
  // The All chip and Clear filter both drop the type and keep the words.
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary\?q=in%3Achat\+dinner">All/);
  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/diary\?q=in%3Achat\+dinner">Clear filter/);
});

test("pagination and the past-the-end notice keep the filter that is running", () => {
  const html = diaryPage({ ...common, entries: [{}], type: "calls", page: 2, entriesHasNext: true });
  // Page 1 is the bare diary path plus the filter — pageHref omits a page-1 param.
  assert.match(html, /rel="prev" href="\/f\/family-1\/devices\/device-1\/diary\?type=calls"/);
  assert.match(html, /rel="next" href="\/f\/family-1\/devices\/device-1\/diary\?page=3&amp;type=calls"/);

  // A search's pager keeps the type too, because the filter narrows those rows.
  const searched = diaryPage({
    ...common,
    type: "calls",
    search: { q: "dinner", results: [{ observed_at: "2026-12-05T18:00:00Z" }], total: 60, described: "“dinner”", page: 2, pageSize: 25 },
  });
  assert.match(searched, /rel="next" href="\/f\/family-1\/devices\/device-1\/diary\?q=dinner&amp;page=3&amp;type=calls"/);
});

test("an unknown type renders no active chip and no clear link, rather than a chip that lies", () => {
  const html = diaryPage({ ...common, type: "unicorn" });
  assert.doesNotMatch(html, /aria-current="true"/);
  assert.doesNotMatch(html, /type-chip active/);
  assert.doesNotMatch(html, /Clear filter/);
  // The row is still there, offering every word.
  assert.match(html, /<ul class="type-chips" aria-label="Filter by event type">/);
});

test("the row is pure server-rendered links: no script, no inline style, no handlers", () => {
  for (const type of [undefined, "", "calls", "snapshot"]) {
    const html = diaryPage({ ...common, type });
    assert.doesNotMatch(html, /<script/i, `no script for type=${JSON.stringify(type)}`);
    assert.doesNotMatch(html, /\son(click|change|submit)=/i, `no handlers for type=${JSON.stringify(type)}`);
    assert.doesNotMatch(html, /style="/, `no inline style for type=${JSON.stringify(type)}`);
  }
});

test("a hostile type value is never reflected into the page", () => {
  const html = typeChips({ action: diaryPath, type: "<script>alert(1)</script>" });
  // Unknown, so no chip is active and nothing repeats the value back — not
  // raw, not escaped: the row simply does not echo what it cannot resolve.
  // Case-insensitive: an uppercase <SCRIPT> is the same tag to a browser.
  assert.doesNotMatch(html, /<script>/i);
  assert.doesNotMatch(html, /&lt;script&gt;/i);
  assert.doesNotMatch(html, /Clear filter/);
  assert.match(html, /<ul class="type-chips" aria-label="Filter by event type">/);
});

test("pageHref carries the type param beside q and page", () => {
  assert.equal(pageHref(diaryPath), diaryPath);
  assert.equal(pageHref(diaryPath, { type: "calls" }), `${diaryPath}?type=calls`);
  assert.equal(pageHref(diaryPath, { q: "dinner", type: "calls" }), `${diaryPath}?q=dinner&type=calls`);
  assert.equal(pageHref(diaryPath, { page: 2, type: "calls" }), `${diaryPath}?page=2&type=calls`);
});

test("the chips are styled at the 44px floor in the components layer, wrap, and print clean", () => {
  const start = CSS.indexOf("@layer components {");
  const next = CSS.indexOf("\n@layer ", start + 1);
  const components = CSS.slice(start, next === -1 ? CSS.length : next);

  const row = components.match(/\.type-chips \{([^}]*)\}/);
  assert.ok(row, "the chip row has its own rule");
  assert.match(row[1], /display: flex/);
  assert.match(row[1], /flex-wrap: wrap/);
  assert.match(row[1], /list-style: none/);

  const chip = components.match(/\.type-chip \{([^}]*)\}/);
  assert.ok(chip, "the chip has its own rule");
  assert.match(chip[1], /min-height: 44px/);
  assert.match(chip[1], /overflow-wrap: anywhere/);

  const active = components.match(/\.type-chip\.active \{([^}]*)\}/);
  assert.ok(active, "the active chip is drawn in the accent pair");
  assert.match(active[1], /background: var\(--accent-soft\)/);

  // The row is a control, not a document: paper does not print it.
  assert.match(CSS, /@media print \{[^}]*\.type-chips[^}]*display: none/);
  // Forced colours keep the chip's border in the system ink.
  assert.match(CSS, /@media \(forced-colors: active\) \{[\s\S]*\.type-chip, \.policy-actions \{ border-color: CanvasText; \}/);
});
