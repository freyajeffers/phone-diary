// The implicit flow is gone, and the code flow is bound to this server.
//
// Two defects lived in one handler. The portal rendered a page for an OAuth callback that
// arrived with no code, and that page read `#access_token=…` out of the URL and posted it
// back — a bearer credential in a place every extension, history entry and screenshot can
// read. And the code flow trusted `exchangeCodeForSession`, whose verifier lives in the
// browser's storage, so a code could be spent by anyone holding it.
//
// What replaces them: no fragment page, no client-side token handling, and a PKCE verifier
// that never leaves this process.

import assert from "node:assert/strict";
import test from "node:test";

import { PORTAL_AUTH_JS } from "../src/assets.js";
import * as views from "../src/views.js";
import { indexSource, routes } from "./source-bundle.mjs";

test("there is no fragment callback page to render", () => {
  assert.equal(
    Object.hasOwn(views, "fragmentCallbackPage"),
    false,
    "a page that reads tokens out of the URL is the defect, not the fallback",
  );
});

test("the browser script never reads a token out of the URL fragment", () => {
  assert.doesNotMatch(PORTAL_AUTH_JS, /location\.hash/);
  assert.doesNotMatch(PORTAL_AUTH_JS, /history\.replaceState/);
  assert.doesNotMatch(PORTAL_AUTH_JS, /access_token/);
  // The action key the fragment handler dispatched is not in the table at all any more.
  assert.doesNotMatch(PORTAL_AUTH_JS, /fragment:\s*async/);
});

test("the token endpoint is not registered, and nothing asks for it", () => {
  // The raw Supabase JWT used to be served to page JavaScript here so the SDK could start a
  // WebAuthn ceremony. The ceremony is proxied instead (see `passkeys.test.mjs`).
  const registered = routes().map((entry) => `${entry.method.toUpperCase()} ${entry.path}`);
  assert.equal(registered.includes("GET /auth/session/token"), false);
  assert.doesNotMatch(PORTAL_AUTH_JS, /session\/token/);
});

test("the browser never receives an access token at all", () => {
  // Every `access_token` mention in the shared script was a credential moving into page
  // memory. Only the refresh token is posted back, and the server spends it at GoTrue.
  assert.match(PORTAL_AUTH_JS, /post\("\/auth\/session", \{ refresh_token: data\.session\.refresh_token \}/);
});

test("the callback is still registered, and answers both halves", () => {
  const source = indexSource();
  assert.match(source, /app\.get\("\/auth\/callback", getAuthCallback\)/);
  // The button that spends a magic-link token is unchanged: it was never part of the
  // implicit flow.
  assert.match(source, /app\.post\("\/auth\/callback", postAuthCallback\)/);
});
