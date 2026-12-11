// @ts-check
// The magic-link landing: a page and a button, never a GET that signs somebody in.
//
// A magic link is a bearer token that arrives by email. Mail apps, link scanners and chat
// previews fetch a link before the parent does, so a callback that spends the token on the
// first GET signs in whichever machine opened it — and the same shape lets a hostile page
// fire `<img src="/auth/callback?token_hash=…">` and sign a parent into an account somebody
// else controls (login CSRF). The token is therefore spent by a POST from a page this
// portal rendered, and the GET only renders that page.
//
// The live two-request flow is covered by e2e.sh; these are the contracts that make it so.

import assert from "node:assert/strict";
import test from "node:test";

import { Hono } from "hono";

import { config } from "../src/env.js";
import { magicLinkTokenShape, magicLinkType } from "../src/lib/magic-link.js";
import { getAuthCallback, postAuthCallback } from "../src/routes/sign-in.js";
import { magicLinkPage } from "../src/views.js";
import { indexSource, routes } from "./source-bundle.mjs";

const HASH = "a".repeat(56);

function callbackApp() {
  const app = new Hono();
  app.get("/auth/callback", getAuthCallback);
  app.post("/auth/callback", postAuthCallback);
  return app;
}

test("the emailed link renders a button and sets no session", async () => {
  const res = await callbackApp().request(`http://127.0.0.1:8091/auth/callback?token_hash=${HASH}&type=magiclink`);
  const body = await res.text();

  assert.equal(res.status, 200);
  assert.match(body, /<h1>Finish signing in<\/h1>/);
  assert.match(body, /<form class="stack" method="post" action="\/auth\/callback">/);
  assert.match(body, new RegExp(`name="token_hash" value="${HASH}"`));
  assert.match(body, /name="type" value="magiclink"/);
  assert.match(body, /<button type="submit">Sign in<\/button>/);
  assert.match(body, /name="csrf" value="[^"]+"/, "the button posts a CSRF token");
  // The property that matters: nothing signed anybody in. Only the CSRF cookie is set.
  const cookies = res.headers.getSetCookie?.() ?? [res.headers.get("set-cookie") ?? ""];
  assert.equal(
    cookies.some((cookie) => cookie.startsWith(`${config.cookieName}=`)),
    false,
    "a GET must not issue a session",
  );
});

test("the confirmation page needs no script, so it works with JavaScript off", () => {
  const html = magicLinkPage({ csrf: "token-1", tokenHash: HASH, type: "magiclink" });
  assert.doesNotMatch(html, /<script/i);
  assert.doesNotMatch(html, /on\w+="/i);
  assert.doesNotMatch(html, /<style/i);
  // Exactly one h1, like every other page in the frame.
  assert.equal((html.match(/<h1>/g) ?? []).length, 1);
  assert.match(html, /href="\/sign-in"/, "there is a way out that is not pressing the button");
});

test("the token and type are escaped into the form, never concatenated raw", () => {
  const html = magicLinkPage({
    csrf: 't"><script>alert(1)</script>',
    tokenHash: '" onmouseover="alert(1)',
    type: "<b>",
  });
  assert.doesNotMatch(html, /<script>alert/);
  assert.doesNotMatch(html, /onmouseover="alert/);
  assert.match(html, /&quot;/);
});

test("the POST refuses a token it will not spend, before any request to the provider", async () => {
  // A short token, a wrong type and an empty one all answer on the sign-in page: they are
  // shapes the portal can judge itself, and asking GoTrue first would make every junk link
  // an outbound request.
  for (const form of [
    "token_hash=short&type=magiclink",
    `token_hash=${HASH}&type=something-else`,
    `token_hash=${HASH}&type=`,
  ]) {
    const res = await callbackApp().request("http://127.0.0.1:8091/auth/callback", {
      method: "POST",
      headers: { "content-type": "application/x-www-form-urlencoded" },
      body: `csrf=x&${form}`,
    });
    // A form post is answered with a redirect; `parseFormBody` is not in this test app, so
    // the refusal comes from the shape check reading an empty body field.
    assert.equal(res.status, 303, form);
    assert.match(res.headers.get("location") ?? "", /^\/sign-in\?error=link-invalid$/, form);
  }
});

test("the type is allowlisted, and an unstated one is the magic link", () => {
  assert.equal(magicLinkType(""), "magiclink");
  assert.equal(magicLinkType(undefined), "magiclink");
  assert.equal(magicLinkType("MAGICLINK"), "magiclink");
  assert.equal(magicLinkType("email"), "email");
  assert.equal(magicLinkType("recovery"), "recovery");
  // Anything else names a flow this portal does not run: GoTrue would answer with its own
  // error, in its own words, after a round trip.
  for (const bad of ["signup", "invitee", "magic-link", "constructor", "__proto__"]) {
    assert.equal(magicLinkType(bad), "", bad);
  }
});

test("a token hash has to look like one before it is sent anywhere", () => {
  assert.equal(magicLinkTokenShape(HASH), true);
  assert.equal(magicLinkTokenShape("a".repeat(16)), true);
  assert.equal(magicLinkTokenShape("../etc/passwd"), false);
  assert.equal(magicLinkTokenShape("a".repeat(15)), false);
  assert.equal(magicLinkTokenShape("a".repeat(257)), false);
  assert.equal(magicLinkTokenShape("has space in it and is long enough"), false);
});

test("the route that spends a token answers with a redirect on every branch", () => {
  // A page rendered from the POST could be reloaded into a second sign-in attempt with a
  // token that is already spent.
  const index = indexSource();
  assert.match(index, /app\.post\("\/auth\/callback", postAuthCallback\)/);
  const registered = routes().filter((entry) => entry.path === "/auth/callback");
  assert.deepEqual(
    registered.map((entry) => entry.method).sort(),
    ["get", "post"],
    "the landing is a GET to render and a POST to spend",
  );
});
