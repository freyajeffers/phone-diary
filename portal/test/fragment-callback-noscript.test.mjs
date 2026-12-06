// The Google/OAuth callback hands its result back in the URL fragment, which only a
// script can read. A browser with JavaScript switched off therefore sat on "Signing you
// in…" forever, with nothing on the page saying why. This pins the fallback that tells
// that parent what happened and which way in still works.

import assert from "node:assert/strict";
import test from "node:test";

import { fragmentCallbackPage } from "../src/views.js";

test("the fragment callback page explains itself to a browser without scripts", () => {
  const html = fragmentCallbackPage({ csrf: "token-3" });
  const noscript = html.match(/<noscript>([\s\S]*?)<\/noscript>/)?.[1] ?? "";
  assert.ok(noscript, "fragmentCallbackPage should carry a <noscript> fallback");
  assert.match(noscript, /needs JavaScript/i);
  assert.match(noscript, /role="alert"/);
  assert.match(noscript, /href="\/sign-in"/);
  // The claim has to be true: /auth/callback verifies a magic-link token hash on the
  // server, so the email path really does finish without a script.
  assert.match(noscript, /email link/i);
  assert.doesNotMatch(noscript, /<script/i);
});

test("the fallback keeps the page inside the CSP the route already allows", () => {
  // No inline script, no style, no event handler: text and a same-origin link, so
  // `script-src 'self'` stays intact for the callback page.
  const html = fragmentCallbackPage({ csrf: "token-4" });
  assert.doesNotMatch(html, /on\w+="/i);
  assert.doesNotMatch(html, /<style/i);
});

test("the scripted path is untouched", () => {
  // The handler and its configuration still ship: the fallback is additive, and a
  // browser with scripts must not see two competing instructions.
  const html = fragmentCallbackPage({ csrf: "token-5" });
  assert.match(html, /<script type="application\/json" id="pd-auth-config">/);
  assert.match(html, /<script src="\/assets\/portal-auth.js"><\/script>/);
  assert.match(html, /id="pd-auth-error"/);
});
