import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import {
  badRequestPage,
  errorPage,
  forbiddenPage,
  formatByteLimit,
  notFoundPage,
  payloadTooLargePage,
  rateLimitedPage,
  serverErrorPage,
} from "../src/views.js";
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

test("badRequestPage and payloadTooLargePage render dedicated status labels, limits, and contextual family/device links", () => {
  assert.equal(formatByteLimit(5 * 1024 * 1024), "5 MiB");
  assert.equal(formatByteLimit(256 * 1024), "256 KiB");
  assert.equal(formatByteLimit(512), "512 B");
  assert.equal(formatByteLimit(0), "");

  const badHtml = badRequestPage({
    reason: "invalid_bundle",
    requestId: "req-400",
    signedIn: true,
    familyHref: "/f/fam1",
    deviceHref: "/f/fam1/devices/dev1",
  });
  assert.match(badHtml, /Error 400 · Invalid request/);
  assert.match(badHtml, /<h1>This request could not be read<\/h1>/);
  assert.match(badHtml, /Phone Diary offline bundle/);
  assert.match(badHtml, /req-400/);
  assert.match(badHtml, /class="button" href="\/f\/fam1\/devices\/dev1">Back to this phone<\/a>/);
  assert.match(badHtml, /href="\/f\/fam1">Go to family overview<\/a>/);
  assert.match(badHtml, /href="\/account">Your account<\/a>/);

  const largeHtml = payloadTooLargePage({
    limitBytes: 5 * 1024 * 1024,
    requestId: "req-413",
    signedIn: true,
    familyHref: "/f/fam1",
    deviceHref: "/f/fam1/devices/dev1",
  });
  assert.match(largeHtml, /Error 413 · Request too large/);
  assert.match(largeHtml, /<h1>This file is too large to upload<\/h1>/);
  assert.match(largeHtml, /5 MiB/);
  assert.match(largeHtml, /req-413/);
  assert.match(largeHtml, /class="button" href="\/f\/fam1\/devices\/dev1">Back to this phone<\/a>/);
  assert.match(largeHtml, /href="\/f\/fam1">Go to family overview<\/a>/);
  assert.match(largeHtml, /href="\/account">Your account<\/a>/);

  const forbiddenHtml = forbiddenPage({ reason: "origin", requestId: "req-403", signedIn: true, familyHref: "/f/fam1" });
  assert.match(forbiddenHtml, /Error 403 · Request refused/);
  assert.match(forbiddenHtml, /another site/);
  assert.match(forbiddenHtml, /href="\/f\/fam1">Go to family overview<\/a>/);

  const rateHtml = rateLimitedPage({ retryAfterSeconds: 180, requestId: "req-429" });
  assert.match(rateHtml, /Error 429 · Too many attempts/);
  assert.match(rateHtml, /<h1>Please wait a moment<\/h1>/);
  assert.match(rateHtml, /3 minutes/);
  assert.match(rateHtml, /href="\/sign-in">Back to sign in<\/a>/);
});

// ---------------------------------------------------------------------------
// The wiring — the pages above are only worth anything if the handlers use them
// ---------------------------------------------------------------------------

const notFoundRoute = functionSource("notFoundHandler");
const onErrorRoute = functionSource("errorHandler");
const boundarySource = functionSource("renderErrorResponse");

test("the not-found handler uses the unified error boundary and stays off the database", () => {
  assert.ok(notFoundRoute.length > 0, "notFound handler should remain identifiable");
  assert.match(notFoundRoute, /renderErrorResponse\(c, ERROR_CATALOG\.notFound/);
  assert.doesNotMatch(notFoundRoute, /readSessionCookie|loadSession\(/);
  assert.doesNotMatch(notFoundRoute, /stack|pathname|url/i);
});

test("the error handler classifies errors through the unified boundary and logs detail server-side", () => {
  assert.ok(onErrorRoute.length > 0, "onError handler should remain identifiable");
  assert.match(onErrorRoute, /randomUUID\(\)/);
  assert.match(onErrorRoute, /X-Request-Id/);
  assert.match(onErrorRoute, /console\.error/);
  assert.match(onErrorRoute, /classifyError\(err\)/);
  assert.match(onErrorRoute, /renderErrorResponse\(c, descriptor/);
  assert.match(boundarySource, /notFoundPage|badRequestPage|payloadTooLargePage|serverErrorPage/);
  assert.doesNotMatch(boundarySource, /loadSession\(/);
});
