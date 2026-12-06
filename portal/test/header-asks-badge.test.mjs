import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import { CSS, layout } from "../src/views.js";
import { pendingAsksCount } from "../src/lib/queries.js";

// The header is the only part of the portal a parent sees on every page. Two things were
// missing from it. A child who is waiting on an answer was counted only on the page she
// had to open first — every other page looked like a quiet day — and the single-link
// Account nav carried no current-page state, so the one header link a signed-in parent
// uses most never said it was the page she was on.

const here = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(here, "../src/index.js"), "utf8");

const family = { id: "family-1", name: "Our family" };

/**
 * The family navigation, and its links, read back out of a rendered page.
 *
 * Anchors here contain spans of their own (the badge), so a helper that reads the URL and
 * the content rather than pattern-matching the whole link keeps the assertions about what
 * a screen reader would hear rather than about the order two spans happen to be in.
 *
 * @param {string} html
 */
function familyNav(html) {
  const nav = html.match(/<nav aria-label="Family navigation">([\s\S]*?)<\/nav>/)?.[1];
  assert.ok(nav, "a family page should render the family navigation");
  return nav;
}

/** @param {string} nav */
function navLinks(nav) {
  return [...nav.matchAll(/<a href="([^"]+)"([^>]*)>([\s\S]*?)<\/a>/g)].map((m) => ({
    href: m[1],
    attrs: m[2],
    content: m[3],
  }));
}

/**
 * What the link is called, with the aria-hidden parts removed and whitespace collapsed the
 * way a screen reader does before it speaks.
 *
 * @param {string} content
 */
function spokenName(content) {
  const hidden = content.replace(/<span class="pill" aria-hidden="true">[\s\S]*?<\/span>/g, "");
  return hidden.replace(/<[^>]+>/g, "").replace(/\s+/g, " ").trim();
}

/** @param {string} html */
function requestsLink(html) {
  const link = navLinks(familyNav(html)).find((l) => l.href === `/f/${family.id}/requests`);
  assert.ok(link, "the family navigation should reach Requests");
  return link;
}

/**
 * A Supabase query builder that records what was asked of it, then resolves a count.
 * The real builder is thenable and this one is too, because `pendingAsksCount` awaits the
 * chain after its last filter.
 *
 * @param {{count?: number|null, error?: any}} result
 */
function countingClient({ count = 0, error = null } = {}) {
  /** @type {Array<{ method: string, args: any[] }>} */
  const calls = [];
  const builder = {
    /** @param {string} columns @param {any} [options] */
    select(columns, options) {
      calls.push({ method: "select", args: [columns, options] });
      return builder;
    },
    /** @param {string} column @param {any} value */
    eq(column, value) {
      calls.push({ method: "eq", args: [column, value] });
      return builder;
    },
    /** @param {(value: any) => any} resolve @param {(reason: any) => any} reject */
    then(resolve, reject) {
      return Promise.resolve({ data: null, count, error }).then(resolve, reject);
    },
  };
  return {
    calls,
    client: {
      /** @param {string} table */
      from(table) {
        calls.push({ method: "from", args: [table] });
        return builder;
      },
    },
  };
}

// ---------------------------------------------------------------------------
// The badge itself
// ---------------------------------------------------------------------------

test("a waiting child is counted in the header of every family page", () => {
  for (const current of ["overview", "requests", "reports"]) {
    const html = layout({ title: "Home", familyId: family.id, current, body: "", pendingAsksCount: 2 });
    const link = requestsLink(html);
    assert.match(link.content, /<span class="pill" aria-hidden="true">2<\/span>/, `${current} page: count pill`);
    assert.equal(spokenName(link.content), "Requests (2 pending)", `${current} page: spoken name`);
  }
});

test("the count is not in two places at once for a screen reader", () => {
  const link = requestsLink(layout({ title: "Home", familyId: family.id, body: "", pendingAsksCount: 2 }));
  // The digits are decoration once the sentence says the same number; read literally the
  // link would be "Requests 2 (2 pending)".
  assert.match(link.content, /<span class="sr-only">\(2 pending\)<\/span>/);
  const ariaHidden = link.content.match(/<span class="pill" aria-hidden="true">2<\/span>/);
  assert.ok(ariaHidden, "the pill must be hidden from the assistive tree");
  // WCAG 2.5.3: the visible words have to start the spoken name, so speech input can say
  // what the label says.
  assert.ok(spokenName(link.content).startsWith("Requests"));
});

test("one ask is counted in the singular sentence a person would say", () => {
  const link = requestsLink(layout({ title: "Home", familyId: family.id, body: "", pendingAsksCount: 1 }));
  assert.equal(spokenName(link.content), "Requests (1 pending)");
  assert.match(link.content, /<span class="pill" aria-hidden="true">1<\/span>/);
});

test("a quiet day shows no badge at all", () => {
  for (const pendingAsksCount of [0, undefined, null]) {
    const html = layout({ title: "Home", familyId: family.id, body: "", pendingAsksCount });
    const link = requestsLink(html);
    assert.equal(link.content, "Requests", `count ${String(pendingAsksCount)} should render no badge`);
    assert.doesNotMatch(familyNav(html), /pending/);
    assert.doesNotMatch(familyNav(html), /class="pill"/);
  }
});

test("a value that is not a whole count renders nothing rather than a plausible number", () => {
  // The badge is the only figure on the page a parent cannot check against a list, so a
  // count that is not a count is left out instead of rounded or escaped into the header.
  for (const pendingAsksCount of [-1, 2.5, Number.NaN, Number.POSITIVE_INFINITY, "2 pending", "<script>x"]) {
    const html = layout({ title: "Home", familyId: family.id, body: "", pendingAsksCount });
    assert.equal(requestsLink(html).content, "Requests", `${String(pendingAsksCount)} should not render a badge`);
    assert.doesNotMatch(html, /<script>x/);
  }
});

test("the badge belongs to the Requests link and nowhere else in the nav", () => {
  const nav = familyNav(layout({ title: "Home", familyId: family.id, current: "overview", body: "", pendingAsksCount: 3 }));
  for (const link of navLinks(nav)) {
    if (link.href === `/f/${family.id}/requests`) assert.match(link.content, /class="pill"/);
    else assert.doesNotMatch(link.content, /class="pill"|pending/, `${link.href} should not carry the count`);
  }
});

test("a page with no family has no Requests link to badged", () => {
  const html = layout({ title: "Your account", email: "parent@example.com", body: "", pendingAsksCount: 4 });
  assert.doesNotMatch(html, /class="pill"/);
  assert.doesNotMatch(html, /Family navigation/);
});

// ---------------------------------------------------------------------------
// aria-current="page"
// ---------------------------------------------------------------------------

test("exactly one link in the family nav is the current page", () => {
  const expected = {
    overview: `/f/${family.id}`,
    requests: `/f/${family.id}/requests`,
    reports: `/f/${family.id}/reports`,
  };
  for (const [key, href] of Object.entries(expected)) {
    const links = navLinks(familyNav(layout({ title: "Home", familyId: family.id, current: key, body: "" })));
    const marked = links.filter((l) => /aria-current="page"/.test(l.attrs));
    assert.equal(marked.length, 1, `${key}: one current link`);
    assert.equal(marked[0].href, href, `${key}: the marked link is the page`);
  }
});

test("a page that is none of the three marks none of them", () => {
  const links = navLinks(familyNav(layout({ title: "Home", familyId: family.id, current: "", body: "" })));
  assert.equal(links.filter((l) => /aria-current="page"/.test(l.attrs)).length, 0);
});

test("the account nav says which account page is open", () => {
  for (const current of ["account", "passkeys", "sessions"]) {
    const html = layout({ title: "Your account", email: "parent@example.com", current, body: "" });
    assert.match(html, /<a href="\/account" aria-current="page">Account<\/a>/, `${current} should be marked`);
  }
});

test("signing out is not the account page", () => {
  const html = layout({ title: "Sign out", email: "parent@example.com", body: "" });
  assert.match(html, /<a href="\/account" >Account<\/a>|href="\/account">Account<\/a>/);
  assert.doesNotMatch(html, /aria-current/);
});

// ---------------------------------------------------------------------------
// The frame keeps its shape
// ---------------------------------------------------------------------------

test("a badge cannot wrap away from the link it counts", () => {
  // The header is a flex row that wraps as a whole; a link that broke between its label
  // and its count would leave a number that belongs to nothing. Pinned because it is a
  // stylesheet rule, not something the markup can promise.
  assert.match(CSS, /header\.bar nav a \{[^}]*white-space: nowrap;/);
  // Skip links are part of the same frame and must survive any header change.
  assert.match(layout({ title: "Home", familyId: family.id, body: "" }), /<a class="skip-link" href="#main-content">Skip to main content<\/a>/);
});

// ---------------------------------------------------------------------------
// The count comes from the database, once, for the whole family
// ---------------------------------------------------------------------------

test("the count asks for pending asks in this family and nothing else", async () => {
  const recording = countingClient({ count: 3 });
  const count = await pendingAsksCount(recording.client, "family-1");

  assert.equal(count, 3);
  assert.deepEqual(recording.calls[0], { method: "from", args: ["time_requests"] });
  assert.deepEqual(recording.calls[1], { method: "select", args: ["id", { count: "exact", head: true }] });
  // The badge must not count a family's answered asks, and must not count another
  // family's rows: RLS would hide those, but the filter is what makes the query honest.
  assert.deepEqual(
    recording.calls.filter((c) => c.method === "eq"),
    [
      { method: "eq", args: ["family_id", "family-1"] },
      { method: "eq", args: ["state", "pending"] },
    ],
  );
});

test("a count the database did not answer is zero, and an error is an error", async () => {
  assert.equal(await pendingAsksCount(countingClient({ count: null }).client, "family-1"), 0);
  await assert.rejects(
    pendingAsksCount(countingClient({ error: { message: "boom" } }).client, "family-1"),
    /boom/,
  );
});

// index.js starts a server at import time and cannot be imported by a test, so the wiring
// is read. The rule these two assert is the one that makes the badge reliable rather than
// a feature of the pages someone remembered: the number lives in the frame.
const routeBlocks = (() => {
  const lines = source.split("\n");
  const starts = [];
  lines.forEach((line, index) => {
    const match = /^app\.(get|post|use)\("([^"]+)"/.exec(line);
    if (match) starts.push({ index, method: match[1], path: match[2] });
  });
  return starts.map((start, k) => ({
    ...start,
    body: lines.slice(start.index, starts[k + 1]?.index ?? lines.length).join("\n"),
  }));
})();

test("every family page gets its frame from the one helper that carries the count", () => {
  const familyRoutes = routeBlocks.filter((r) => r.method !== "use" && r.path.startsWith("/f/"));
  assert.ok(familyRoutes.length > 10, "the family routes should be identifiable");
  for (const route of familyRoutes) {
    assert.doesNotMatch(
      route.body,
      /(^|[^y])layout\(\{/,
      `${route.method.toUpperCase()} ${route.path} renders layout() without the header count`,
    );
  }
  // And the helper is the frame, not a second renderer: it passes the request's count
  // through to the one layout().
  assert.match(source, /function familyLayout\(c, opts\) \{\s*return layout\(\{ \.\.\.opts, pendingAsksCount: c\.get\("pendingAsksCount"\) \?\? 0 \}\);/);
});

test("the family guard counts the asks once, before any page renders", () => {
  const guard = routeBlocks.find((r) => r.method === "use" && r.path === "/f/*");
  assert.ok(guard, "the shared family guard should remain identifiable");
  const counted = guard.body.indexOf('c.set("pendingAsksCount"');
  const rendered = guard.body.indexOf("await next()");
  assert.ok(counted > 0, "the guard should compute the header count");
  assert.ok(counted < rendered, "the count has to be known before the page renders");
  // The family-wide query, not the per-device list the pages already run.
  assert.match(guard.body, /pendingAsksCount\(client, family\.id\)/);
  // A decoration must not turn a working page into a 500.
  assert.match(guard.body, /catch \{\s*c\.set\("pendingAsksCount", 0\);\s*\}/);
});

test("the account pages tell the header which one is open", () => {
  for (const [path, key] of [
    ["/account", "account"],
    ["/account/passkeys", "passkeys"],
    ["/account/sessions", "sessions"],
  ]) {
    const route = routeBlocks.find((r) => r.method === "get" && r.path === path);
    assert.ok(route, `${path} should remain identifiable`);
    assert.match(route.body, new RegExp(`current: "${key}"`), `${path} should mark itself in the account nav`);
  }
});
