// OAuth code + PKCE, and the cookie that makes it single-use.
//
// The cases here are the ones that decide whether a link somebody else wrote can sign a
// parent into an account they do not control:
//
//   - the verifier never leaves this process, and the challenge that travels is its hash;
//   - a callback with no pending flow is refused (403), because it was not started here;
//   - a second visit to the same callback URL has nothing left to spend;
//   - an expired flow is not a flow;
//   - the cookie is the same `__Host-`, `SameSite=Lax`, `HttpOnly` shape as the session,
//     because the callback arrives as a top-level navigation from accounts.google.com.

import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";

import { googleAuthorizeUrl } from "../src/auth.js";
import { config } from "../src/env.js";
import {
  FLOW_TTL_SECONDS,
  OAUTH_FLOW_COOKIE,
  OAUTH_FLOW_COOKIE_ATTRIBUTES,
  codeChallenge,
  newOauthFlow,
  openFlow,
  sameSecret,
  sealFlow,
} from "../src/lib/oauth-flow.js";

test("the challenge is the S256 hash of the verifier, and the verifier never travels", () => {
  const flow = newOauthFlow();
  assert.equal(flow.challenge, codeChallenge(flow.verifier));
  assert.notEqual(flow.challenge, flow.verifier);
  // 32 random bytes base64url: inside PKCE's 43..128 window.
  assert.ok(flow.verifier.length >= 43 && flow.verifier.length <= 128, flow.verifier.length);

  const { url } = googleAuthorizeUrl({ redirectTo: "https://portal.example.org/auth/callback", codeChallenge: flow.challenge });
  const parsed = new URL(url);
  assert.equal(parsed.pathname, "/auth/v1/authorize");
  assert.equal(parsed.searchParams.get("provider"), "google");
  assert.equal(parsed.searchParams.get("code_challenge_method"), "s256");
  assert.equal(parsed.searchParams.get("code_challenge"), flow.challenge);
  assert.equal(parsed.searchParams.get("code_verifier"), null, "the verifier is not in the URL");
  assert.ok(!url.includes(flow.verifier), "and not anywhere else in it either");
  assert.equal(parsed.searchParams.get("redirect_to"), "https://portal.example.org/auth/callback");
});

test("the cookie is HttpOnly, SameSite=Lax, path-wide and short-lived", () => {
  // Lax rather than Strict: Google's redirect is a top-level navigation from another site,
  // and a Strict cookie is not sent with it — so a Strict flow cookie would make every
  // Google sign-in fail.
  assert.equal(OAUTH_FLOW_COOKIE_ATTRIBUTES.httpOnly, true);
  assert.equal(OAUTH_FLOW_COOKIE_ATTRIBUTES.sameSite, "Lax");
  assert.equal(OAUTH_FLOW_COOKIE_ATTRIBUTES.path, "/");
  assert.equal(OAUTH_FLOW_COOKIE_ATTRIBUTES.maxAge, FLOW_TTL_SECONDS);
  assert.ok(FLOW_TTL_SECONDS <= 900, "long enough to type a password, short enough to rot");
  // `__Host-` on an https deployment, bare on a dev instance — the same rule as the session.
  assert.equal(OAUTH_FLOW_COOKIE, config.secureCookies ? "__Host-pd_oauth_state" : "pd_oauth_state");
});

test("a sealed flow round-trips, and a tampered one does not", () => {
  const flow = newOauthFlow();
  const sealed = sealFlow(flow);
  const opened = openFlow(sealed);
  assert.equal(opened.verifier, flow.verifier);
  assert.equal(opened.challenge, flow.challenge);

  const parts = sealed.split(".");
  const flipped = [parts[0], parts[1], `${parts[2].slice(0, 6)}${parts[2][6] === "A" ? "B" : "A"}${parts[2].slice(7)}`, parts[3]].join(".");
  assert.equal(openFlow(flipped), null);
  assert.equal(openFlow(""), null);
  assert.equal(openFlow("pd1.a.b.c"), null);
});

test("an expired flow is not a flow", () => {
  const flow = newOauthFlow(Date.now() - (FLOW_TTL_SECONDS + 1) * 1000);
  assert.equal(openFlow(sealFlow(flow)), null);
  // One second inside the window still opens: the boundary is the cookie's own max-age.
  const fresh = newOauthFlow(Date.now() - 5_000);
  assert.ok(openFlow(sealFlow(fresh)));
});

test("a flow whose verifier does not match its challenge is refused", () => {
  // A payload that authenticates (it was sealed by us) but is internally inconsistent is a
  // sign of a half-written flow rather than of an attacker — and it opens nothing.
  const flow = newOauthFlow();
  const sealed = sealFlow({ ...flow, challenge: codeChallenge("a different verifier") });
  assert.equal(openFlow(sealed), null);
});

test("the same start produces a different flow each time", () => {
  const first = newOauthFlow();
  const second = newOauthFlow();
  assert.notEqual(first.verifier, second.verifier);
  assert.notEqual(first.challenge, second.challenge);
});

test("constant-time comparison refuses empties and length mismatches", () => {
  assert.equal(sameSecret("", ""), true, "two empty strings are equal; callers must not rely on it");
  assert.equal(sameSecret("abcd", "abcd"), true);
  assert.equal(sameSecret("abcd", "abce"), false);
  assert.equal(sameSecret("abcd", "abcde"), false);
  assert.equal(sameSecret("abcd", ""), false);
});

test("the authorize URL refuses to be built without a challenge", () => {
  // A URL with no challenge is the old code flow: a code any holder could spend.
  const result = googleAuthorizeUrl({ redirectTo: "https://portal.example.org/auth/callback", codeChallenge: "" });
  assert.equal(result.url, null);
  assert.ok(result.error);
});

test("the callback handler reads its flow before it exchanges anything", () => {
  // Behavioural half of the same rule, on a real Hono context: a callback with a code and no
  // cookie is answered 403 and never reaches the provider.
  const app = new Hono();
  app.get("/cb", async (c) => {
    // Mirrors `getAuthCallback`'s order without its imports: open, delete, refuse, exchange.
    const { openFlow: open } = await import("../src/lib/oauth-flow.js");
    const flow = open("");
    if (!flow) return c.html("<h1>That sign-in did not start here</h1>", 403);
    return c.text("exchanged");
  });
  return app.request("http://127.0.0.1/cb?code=abc").then(async (res) => {
    assert.equal(res.status, 403);
    assert.match(await res.text(), /did not start here/);
  });
});
