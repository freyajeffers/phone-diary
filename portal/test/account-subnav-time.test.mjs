// @ts-check
import assert from "node:assert/strict";
import test from "node:test";

import { accountPage, accountSubNav, passkeysPage, sessionsPage } from "../src/views.js";

// The account corner's shared navigation and its timestamps.
//
// The Stage 1A audit proves every page is well-formed; this file holds the two behaviours
// that audit cannot see — that all three account pages carry the same navigation with the
// current one marked, and that a `<time>` names its moment in a form a machine and a
// tooltip can use, with words a parent can still scan.

const NOW = "2026-12-06T18:00:00Z";
const EARLIER = "2026-12-05T10:00:00Z";
const LATER = "2026-12-06T18:30:00Z";
const email = "parent@example.com";
const csrf = "csrf-token";

const current = {
  id: "0b7f9d0e-1a2b-4c3d-8e4f-5a6b7c8d9e0f",
  user_agent: "",
  started_at: EARLIER,
  last_seen_at: NOW,
  idle_expires_at: LATER,
};
const laptop = {
  id: "1c8e0f1a-2b3c-4d5e-9f60-6b7c8d9e0f1a",
  user_agent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) AppleWebKit/605.1.15 Version/18.1 Safari/605.1.15",
  started_at: EARLIER,
  last_seen_at: NOW,
  idle_expires_at: LATER,
};

/** Every `<time>` element in a page, as its two attributes and its words. @param {string} html */
function timeElements(html) {
  return [...html.matchAll(/<time\b([^>]*)>([^<]*)<\/time>/g)].map(([, attributes, words]) => ({
    attributes,
    words,
    datetime: /\bdatetime="([^"]*)"/.exec(attributes)?.[1] ?? "",
    title: /\btitle="([^"]*)"/.exec(attributes)?.[1] ?? "",
  }));
}

test("all three account pages carry the same sub-nav, with this page marked", () => {
  const pages = {
    account: accountPage({ email, providers: ["google"], passkeys: 1 }),
    passkeys: passkeysPage({ csrf, email, passkeys: [] }),
    sessions: sessionsPage({ csrf, sessions: [current], currentSessionId: current.id }),
  };
  // The page under test is the one the caller names; each page passes its own key. The
  // three hrefs and labels come from one function, so this asserts the function is used.
  for (const [name, html] of Object.entries(pages)) {
    const navs = [...html.matchAll(/<nav class="subnav" aria-label="Account navigation">([\s\S]*?)<\/nav>/g)];
    assert.equal(navs.length, 1, `${name} should carry exactly one account sub-nav`);
    const links = [...navs[0][1].matchAll(/<a href="([^"]+)"([^>]*)>([^<]+)<\/a>/g)].map(([, href, attributes, label]) => ({
      href,
      label,
      current: /aria-current="page"/.test(attributes),
    }));
    assert.deepEqual(
      links.map((link) => link.href),
      ["/account", "/account/passkeys", "/account/sessions"],
      `${name} should link to all three account pages, in one order`,
    );
    assert.deepEqual(
      links.map((link) => link.label),
      ["Account", "Passkeys", "Sessions"],
    );
    // Exactly one link is the current page, and a page that marks none would leave a
    // screen reader with no way to tell which of the three it is on.
    assert.equal(links.filter((link) => link.current).length, 1, `${name} should mark one link current`);
  }
});

test("the current page is the one the render was for", () => {
  const rendered = passkeysPage({ csrf, email, passkeys: [] });
  assert.match(rendered, /<a href="\/account\/passkeys" aria-current="page">Passkeys<\/a>/);
  assert.doesNotMatch(rendered, /<a href="\/account" aria-current/);
  // A nav rendered with no page marks nothing — it is a navigation, not a claim about
  // where the reader is; the route that knows the page is the one that passes the key.
  assert.doesNotMatch(accountSubNav(""), /aria-current/);
});

test("a session time says how long ago and exactly when", () => {
  const html = sessionsPage({ csrf, sessions: [current, laptop], currentSessionId: current.id });
  const times = timeElements(html);
  // Four per row: signed in, last used, ends if unused — the fixture renders two rows, and
  // the current row has no "signed in" column of its own.
  assert.ok(times.length >= 6, `expected the session list's times, found ${times.length}`);
  for (const time of times) {
    assert.match(time.datetime, /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/, "datetime must be ISO");
    // The tooltip is the moment the datetime names, in words a parent can compare with a
    // statement, and it names its zone because the server does not know the reader's.
    assert.match(time.title, / UTC$/, `every <time> needs its exact moment; got ${JSON.stringify(time)}`);
  }
  assert.ok(
    times.some((time) => time.title === "Dec 6, 2026, 6:00 PM UTC"),
    "the moment should be the session's own value, not the render time",
  );
  // The words stay relative: the tooltip is for the exact moment, and replacing the relative
  // words with a date would make the list harder to scan, not easier. They are asserted by
  // shape rather than as a fixed bucket — "5 hours ago" was true when this was written and
  // false an hour later, which made the gate fail on the clock rather than on the code.
  assert.ok(
    times.some((time) => /^\d+ (minutes?|hours?|days?) ago$/.test(time.words)),
    `the list should speak relatively; got ${JSON.stringify(times.map((time) => time.words))}`,
  );
  assert.ok(
    times.some((time) => time.words !== "just now" && time.title === "Dec 6, 2026, 6:00 PM UTC"),
    "the relative words belong to the session's own moment",
  );
});

test("a passkey's added date carries the same exact moment", () => {
  const html = passkeysPage({
    csrf,
    email,
    passkeys: [{ id: "k1", friendly_name: "Pixel", created_at: EARLIER }],
  });
  const [added] = timeElements(html);
  assert.equal(added.datetime, "2026-12-05T10:00:00.000Z");
  assert.equal(added.title, "Dec 5, 2026, 10:00 AM UTC");
});

test("a blank time is words, never an element with an empty value", () => {
  const html = sessionsPage({
    csrf,
    sessions: [{ ...current, started_at: null, last_seen_at: null, idle_expires_at: null }],
    currentSessionId: current.id,
  });
  for (const time of timeElements(html)) {
    assert.ok(time.datetime && time.title, "no <time> without both values");
  }
  assert.match(html, /<td data-label="Last used">never<\/td>/);
});
