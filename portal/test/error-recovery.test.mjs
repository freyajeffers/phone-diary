import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import { errorPage, formErrorSentence, notFoundPage, serverErrorPage } from "../src/views.js";
import { bundle, functionSource } from "./source-bundle.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const source = bundle();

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

const notFoundRoute = functionSource("notFoundHandler");
const onErrorRoute = functionSource("errorHandler");

test("the not-found handler negotiates HTML recovery pages, preserves JSON, and stays off the database", () => {
  assert.ok(notFoundRoute.length > 0, "notFound handler should remain identifiable");
  assert.match(notFoundRoute, /prefersHtml\(c\)/);
  assert.match(notFoundRoute, /notFoundPage\(\{ signedIn: Boolean\(session\) \}\)/);
  assert.match(notFoundRoute, /readSessionCookie\(c\.req\.raw\)/);
  assert.match(notFoundRoute, /c\.json\(\{ error: "not_found", message: "resource not found" \}, 404\)/);
  assert.doesNotMatch(notFoundRoute, /loadSession\(/, "a 404 must not query the database");
  assert.doesNotMatch(notFoundRoute, /stack|pathname|url/i, "a 404 must not reflect the requested URL");
});

test("the error handler negotiates HTML recovery pages, preserves JSON with request id, and suppresses POST reload", () => {
  assert.ok(onErrorRoute.length > 0, "onError handler should remain identifiable");
  assert.match(onErrorRoute, /randomUUID\(\)/);
  assert.match(onErrorRoute, /X-Request-Id/);
  assert.match(onErrorRoute, /console\.error/);
  assert.match(onErrorRoute, /prefersHtml\(c\)/);
  assert.match(onErrorRoute, /serverErrorPage\(/);
  assert.match(onErrorRoute, /c\.req\.method === "GET"/);
  assert.match(onErrorRoute, /internal server error/);
  assert.match(onErrorRoute, /500/);
});

test("confirm-unenroll is a registered form error code that tells the parent to type UNENROLL", () => {
  const sentence = formErrorSentence("confirm-unenroll");
  assert.ok(sentence.length > 0, "confirm-unenroll must resolve to a non-empty sentence");
  assert.match(sentence, /UNENROLL/);
});
