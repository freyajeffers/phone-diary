// @ts-check
// Sign-out is the one control on the portal that a hostile page can reach without a
// click: a GET is fired by prefetchers, link scanners, and any page that can include an
// <img src>. These tests pin the shape that makes that impossible — a POST form carrying
// the double-submit token, and a GET that only asks.
//
// The live behaviour (a real GET leaving the session alive, a real POST ending it) is
// covered by e2e.sh, which is the only place a route can be exercised: index.js starts a
// server at import time and cannot be imported by a unit test.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import {
  layout,
  signOutForm,
  signOutPage,
  SIGN_OUT_SLOT,
} from "../src/views.js";

const here = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(here, "../src/index.js"), "utf8");

test("the header offers sign-out as a POST form, never as a GET link", () => {
  const html = layout({ title: "Home", email: "parent@example.com", body: "<h1>Home</h1>" });
  assert.ok(html.includes(SIGN_OUT_SLOT), "layout should leave the sign-out slot for the token");
  assert.doesNotMatch(html, /<a[^>]+href="\/sign-out"/, "a GET link can be fired without a click");
});

test("the sign-out control carries the double-submit token and posts", () => {
  const form = signOutForm("token-1");
  assert.match(form, /method="post"/);
  assert.match(form, /action="\/sign-out"/);
  assert.match(form, /<input type="hidden" name="csrf" value="token-1">/);
  assert.match(form, /<button type="submit"/);
});

test("the header token is filled in once, by the wrapper every page passes through", () => {
  const start = source.indexOf("function html(c, body, status = 200)");
  const end = source.indexOf("// Read once: the browser needs a client", start);
  assert.ok(start >= 0 && end > start, "html() should remain identifiable");
  const helper = source.slice(start, end);
  assert.match(helper, /painted\.includes\(SIGN_OUT_SLOT\)/);
  // A function replacement: the token is base64url today, but a "$" in it must never be
  // read as a String.replace substitution pattern and silently mangle the page.
  assert.match(helper, /painted\.replace\(SIGN_OUT_SLOT, \(\) => signOutForm\(ensureCsrf\(c\)\)\)/);
});

test("GET /sign-out asks, and ends nothing", () => {
  const start = source.indexOf('app.get("/sign-out"');
  const end = source.indexOf('app.post("/sign-out"', start);
  assert.ok(start >= 0 && end > start, "both sign-out routes should be identifiable");
  const route = source.slice(start, end);
  assert.match(route, /signOutPage\(\{ csrf: ensureCsrf\(c\), email: session\.email \?\? "" \}\)/);
  assert.doesNotMatch(route, /endPortalSession/, "a prefetched GET must not revoke the row");
  assert.doesNotMatch(route, /deleteCookie/, "a prefetched GET must not drop the cookie");
});

test("POST /sign-out checks the token before it ends anything", () => {
  const start = source.indexOf('app.post("/sign-out"');
  const end = source.indexOf("\n// ----", start);
  assert.ok(start >= 0 && end > start, "the POST route should be identifiable");
  const route = source.slice(start, end);

  const check = route.indexOf('formValue(c, "csrf") !== expected');
  const revoke = route.indexOf("endPortalSession");
  assert.ok(check >= 0, "the route should compare the submitted token with the cookie");
  assert.ok(revoke > check, "revocation must come after the token check");
  assert.match(route, /if \(!expected \|\|/, "a missing cookie must fail closed, not compare equal");

  // The refusal path keeps the session and hands back a token that matches the cookie
  // that is actually present, so the parent's next click works instead of looping.
  assert.match(route, /signOutPage\(\{[\s\S]*?error: "That form had expired/);
  assert.match(route, /\n      400,\n    \);/, "the refusal is a 400, not a silent redirect");
});

test("a refused sign-out says nothing was ended and offers the button again", () => {
  const html = signOutPage({
    csrf: "token-2",
    email: "parent@example.com",
    error: "That form had expired, so nothing was signed out. The button below will work.",
  });
  assert.match(html, /role="alert"/);
  assert.match(html, /nothing was signed out/);
  assert.match(html, /name="csrf" value="token-2"/);
  assert.match(html, /method="post" action="\/sign-out"/);
});

test("the confirmation page names the address it would sign out, escaped", () => {
  const html = signOutPage({ csrf: "t", email: 'parent<img src=x onerror="alert(1)">@example.com' });
  assert.doesNotMatch(html, /<img src=x/);
  assert.match(html, /&lt;img src=x/);
  // Signing out is one browser, not the family's records: the page has to say so, or a
  // parent will assume it stopped the phone.
  assert.match(html, /The phone keeps recording/);
  assert.match(html, /href="\/account\/sessions"/);
});
