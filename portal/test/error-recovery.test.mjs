import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import { errorPage, notFoundPage, serverErrorPage } from "../src/views.js";

const here = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(here, "../src/index.js"), "utf8");

// ---------------------------------------------------------------------------
// The pages themselves
// ---------------------------------------------------------------------------

test("a missing page offers the two destinations that still work", () => {
  const html = notFoundPage({ signedIn: true });
  assert.match(html, /<h1>Page not found<\/h1>/);
  assert.match(html, /role="alert"/);
  // The recommendation: where her families are.
  assert.match(html, /class="button" href="\/">Go to your families<\/a>/);
  // The other thing she may have been on her way to.
  assert.match(html, /class="button secondary" href="\/account">Your account<\/a>/);
  // Not "No such page." — a sentence that tells her nothing about what to do.
  assert.doesNotMatch(html, /No such page/);
});

test("a signed-out visitor is sent to sign in, not to a page that will redirect them there", () => {
  const html = notFoundPage({});
  assert.match(html, /class="button" href="\/sign-in">Sign in<\/a>/);
  assert.match(html, /class="button secondary" href="\/">Portal home<\/a>/);
  assert.doesNotMatch(html, /Go to your families/);
});

test("a page that broke keeps the reference id and offers a way past it", () => {
  const html = serverErrorPage({ requestId: "ab12cd34", retryHref: "/f/f1?days=7", signedIn: true });
  assert.match(html, /<h1>Something went wrong<\/h1>/);
  assert.match(html, /Reference ab12cd34\./);
  assert.match(html, /href="\/f\/f1\?days=7">Reload this page<\/a>/);
  assert.match(html, /class="button" href="\/">Go to your families<\/a>/);
  assert.match(html, /href="\/account">Your account<\/a>/);
  // A session the portal no longer honours is the usual cause of a 500 here, so the
  // repair that actually works must be on the page.
  assert.match(html, /href="\/sign-in">Sign in again<\/a>/);
});

test("a failure on a POST does not offer to reload the POST", () => {
  const html = serverErrorPage({ requestId: "ef56", retryHref: "" });
  assert.doesNotMatch(html, /Reload this page/);
  assert.match(html, /class="button" href="\/sign-in">Sign in again<\/a>/);
});

test("recovery links are escaped like every other value on the page", () => {
  const html = errorPage({ links: [{ href: '/a"b?x=<y>', label: "<script>alert(1)</script>" }] });
  assert.doesNotMatch(html, /<script>alert/);
  assert.match(html, /href="\/a&quot;b\?x=&lt;y&gt;"/);
});

test("no recovery row is rendered when there is nothing extra to offer", () => {
  const html = errorPage({ message: "Try again later." });
  assert.doesNotMatch(html, /class="row"/);
  assert.match(html, /href="\/">Return to home<\/a>/);
});

// ---------------------------------------------------------------------------
// The wiring — the pages above are only worth anything if the handlers use them
// ---------------------------------------------------------------------------

const notFoundStart = source.indexOf("app.notFound((c) =>");
const onErrorStart = source.indexOf("app.onError((err, c) =>", notFoundStart);
const onErrorEnd = source.indexOf("serve({ fetch: app.fetch", onErrorStart);
const notFoundRoute = source.slice(notFoundStart, onErrorStart);
const onErrorRoute = source.slice(onErrorStart, onErrorEnd);

test("the not-found handler renders the recovery page and stays off the database", () => {
  assert.ok(notFoundStart >= 0 && onErrorStart > notFoundStart, "notFound handler should remain identifiable");
  assert.match(notFoundRoute, /notFoundPage\(\{ signedIn: Boolean\(session\) \}\)/);
  assert.match(notFoundRoute, /readSessionCookie\(c\.req\.raw\)/);
  // A 404 must not become a query: loadSession refreshes tokens and touches the
  // session row, and this route only needs to know whether a cookie is present.
  assert.doesNotMatch(notFoundRoute, /loadSession\(/);
  assert.match(notFoundRoute, /404/);
});

test("the error handler renders the recovery page and keeps its session-elsewhere redirect", () => {
  assert.ok(onErrorStart >= 0 && onErrorEnd > onErrorStart, "onError handler should remain identifiable");
  assert.match(onErrorRoute, /serverErrorPage\(\{/);
  assert.match(onErrorRoute, /signedIn: Boolean\(session\)/);
  assert.match(onErrorRoute, /PGRST301/);
  assert.match(onErrorRoute, /notice=session-elsewhere/);
  // Only a GET can be retried by reloading; replaying a POST would double-submit it.
  assert.match(onErrorRoute, /c\.req\.method === "GET"/);
  assert.match(onErrorRoute, /500/);
});
