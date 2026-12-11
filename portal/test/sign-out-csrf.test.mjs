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
import { bundle, functionSource, route as routeSource } from "./source-bundle.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const source = bundle();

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
  const helper = functionSource("html");
  assert.match(helper, /painted\.includes\(SIGN_OUT_SLOT\)/);
  // A function replacement: the token is base64url today, but a "$" in it must never be
  // read as a String.replace substitution pattern and silently mangle the page.
  assert.match(helper, /painted\.replace\(SIGN_OUT_SLOT, \(\) => signOutForm\(ensureCsrf\(c\)\)\)/);
});

test("GET /sign-out asks, and ends nothing", () => {
  const route = routeSource("/sign-out");
  assert.match(route, /body: signOutPage\(\{/);
  assert.match(route, /csrf: ensureCsrf\(c\)/);
  assert.doesNotMatch(route, /endPortalSession/, "a prefetched GET must not revoke the row");
  assert.doesNotMatch(route, /deleteCookie/, "a prefetched GET must not drop the cookie");
});

test("POST /sign-out is covered by the one central guard before it ends anything", () => {
  const route = routeSource("/sign-out", "post");

  // One middleware decides every mutating request (routes/middleware.js, wired in
  // index.js and pinned by csrf-guard.test.mjs), so this handler no longer carries a copy
  // of the comparison. The old shape had two faults the copy could not avoid: an absent
  // cookie and an absent field compared equal, and thirteen routes each had to remember it.
  assert.doesNotMatch(route, /formValue\(c, "csrf"\)/);
  assert.doesNotMatch(route, /getCookie\(c, config\.csrfCookie\)/);
  assert.match(route, /endPortalSession/);
  assert.match(route, /deleteCookie\(c, config\.cookieName/);

  // Every branch redirects, so a stale form cannot be re-posted by a reload and cannot
  // leave the parent on a 400 page that says nothing about what happened.
  assert.doesNotMatch(route, /html\(/);
});

test("a stale sign-out form says nothing was ended, on the page it came from", () => {
  // The refusal path is a 303 to /sign-out?error=session, and the GET reads that key.
  const get = routeSource("/sign-out");
  assert.match(get, /c\.req\.query\("error"\) === "session"/);
  assert.match(get, /nothing was signed out/);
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
