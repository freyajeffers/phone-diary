import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import { publicBaseUrl } from "../src/auth.js";
import { config, normaliseHost } from "../src/env.js";
import { callbackErrorKey, magicLinkFailure } from "../src/lib/magic-link.js";
import { ERRORS, NOTICES, SIGNED_OUT, signInFlash } from "../src/lib/sign-in-flash.js";
import { RETURN_TO_COOKIE, safeReturnPath, sessionUserAgent } from "../src/session.js";
import { signInPage } from "../src/views.js";
import { bundle, route as routeSource } from "./source-bundle.mjs";

// The sign-in page is the one page an attacker can reach without an account, and it is
// the page a parent is most likely to trust blindly. Three separate ways it could be made
// to say something the portal did not write:
//
//   ?notice= and ?error= were reflected verbatim, so a link someone else wrote could put
//   a sentence of their choosing on the real domain;
//   /auth/callback forwarded the provider's own error text into ?error=, so provider
//   internals reached the page;
//   the "where were you going" path had nowhere to live, so every sign-in landed on /.
//
// This file pins the allowlists, the callback mapping, the proxy-header parsing, and the
// return-to validation, plus the two v0.5.3–v0.5.6 behaviours the same files carry.

const here = dirname(fileURLToPath(import.meta.url));
const read = (relative) => readFileSync(join(here, relative), "utf8");
const source = bundle();
const assets = read("../src/assets.js");
const sessionSource = read("../src/session.js");

/** Runs `fn` with `config.publicUrl` set, restoring it afterwards. */
function withPublicUrl(value, fn) {
  const saved = config.publicUrl;
  const savedHosts = config.allowedHosts;
  config.publicUrl = value;
  config.allowedHosts = [...new Set([...savedHosts, normaliseHost("portal.example.com")])];
  try {
    return fn();
  } finally {
    config.publicUrl = saved;
    config.allowedHosts = savedHosts;
  }
}

const req = (headers) => new Request("http://internal/", { headers });

/** The source between two markers, so a contract can be checked where it lives. */
function between(startMarker, endMarker) {
  const start = source.indexOf(startMarker);
  assert.ok(start >= 0, `${startMarker} should remain identifiable`);
  const end = source.indexOf(endMarker, start);
  assert.ok(end > start, `${endMarker} should follow ${startMarker}`);
  return source.slice(start, end);
}

// ---------------------------------------------------------------------------
// T43 — /sign-in may only say what the allowlist says
// ---------------------------------------------------------------------------

test("a notice key becomes the sentence the portal owns", () => {
  assert.equal(
    signInFlash({ notice: "signed-out" }).notice,
    "You are signed out in this browser. The phone is still recording.",
  );
  assert.match(signInFlash({ notice: "session-elsewhere" }).notice, /different Phone Diary/);
  assert.match(signInFlash({ notice: "signed-out-everywhere" }).notice, /every browser/);
});

test("an unknown notice key says nothing at all, whatever it is", () => {
  for (const raw of [
    "<script>alert(1)</script>",
    "Your session ended. Sign in again here to keep recording.",
    "constructor",
    "__proto__",
    "toString",
    " ",
  ]) {
    assert.equal(signInFlash({ notice: raw }).notice, "", raw);
  }
});

test("an unknown error key says nothing at all", () => {
  for (const raw of ["<script>alert(1)</script>", "AuthApiError: invalid claim", "constructor"]) {
    assert.equal(signInFlash({ error: raw }).error, "", raw);
  }
  assert.match(signInFlash({ error: "link-expired" }).error, /expired/);
});

test("a session-ended reason outranks the URL and keeps its own sentence", () => {
  const flash = signInFlash({ signedOut: "idle", notice: "signed-out" });
  assert.match(flash.notice, /after a while without use/);
  // A reason the server would not have written is not a reason.
  assert.equal(signInFlash({ signedOut: "whatever-an-attacker-put-there" }).notice, "");
});

test("every sentence is prose, not a provider code", () => {
  const sentences = [
    ...Object.values(NOTICES),
    ...Object.values(SIGNED_OUT),
    ...Object.values(ERRORS),
  ];
  for (const sentence of sentences) {
    assert.doesNotMatch(sentence, /[<>]/, sentence);
    assert.doesNotMatch(sentence, /_/, `${sentence} carries a provider-style code`);
    assert.doesNotMatch(sentence, /GoTrue|Supabase|AuthApiError|PGRST/, sentence);
    assert.ok(sentence.length > 20 && sentence.length < 200, sentence);
  }
});

test("the sign-in route resolves both query keys through the allowlist", () => {
  const route = routeSource("/sign-in");
  assert.match(route, /signInFlash\(\{/);
  assert.match(route, /notice: String\(c\.req\.query\("notice"\)/);
  assert.match(route, /error: String\(c\.req\.query\("error"\)/);
  // The reflection this replaced. If either pattern returns, a URL can write the page.
  assert.doesNotMatch(route, /NOTICES\[raw\]\s*\?\?\s*raw/);
  assert.doesNotMatch(route, /error\s*=\s*String\(c\.req\.query\("error"\)/);
  // The parent's own notification that the session ended still has to survive.
  assert.match(route, /deleteCookie\(c, "pd_signed_out"/);
});

// ---------------------------------------------------------------------------
// T21 — a provider failure becomes a sentence, never a trace
// ---------------------------------------------------------------------------

test("every provider failure maps to a key the sign-in page knows", () => {
  /** @type {Array<[string, string]>} */
  const cases = [
    ["Email link is invalid or has expired", "link-expired"],
    ["otp_expired", "link-expired"],
    ["Token has expired or is invalid", "link-expired"],
    ["Email link is invalid", "link-invalid"],
    ["invalid claim: missing sub claim", "link-invalid"],
    ["invalid request: both auth code and code verifier should be non-empty", "state-mismatch"],
    ["bad_oauth_state", "state-mismatch"],
    ["access_denied", "cancelled"],
    ["User cancelled the sign-in", "cancelled"],
    ["over_email_send_rate_limit", "rate-limited"],
    ["429", "rate-limited"],
    ["already used", "link-used"],
    ["connection refused", "sign-in-failed"],
  ];
  for (const [raw, key] of cases) {
    assert.equal(callbackErrorKey(raw), key, raw);
    assert.ok(Object.hasOwn(ERRORS, key), `${key} needs a sentence in ERRORS`);
  }
  // Nothing to say is said with nothing.
  assert.equal(callbackErrorKey(""), "");
  assert.equal(callbackErrorKey(null), "");
});

test("the callback forwards a key, and logs the provider text instead of printing it", () => {
  const route = routeSource("/auth/callback");
  assert.match(route, /callbackErrorKey\(errorDescription\)/);
  assert.match(route, /callbackErrorKey\(result\.error\)/);
  assert.match(route, /console\.warn\("portal: sign-in callback refused:"/);
  // The exact line that used to put the provider's words on the page.
  assert.doesNotMatch(route, /sign-in\?error=\$\{encodeURIComponent/);
});

test("an unclassifiable mail failure does not echo what the provider said", () => {
  const failure = magicLinkFailure(
    "AuthApiError: fetch failed for https://project.supabase.co (apikey sb_secret_123)",
  );
  assert.equal(failure.status, 502);
  assert.doesNotMatch(failure.message, /supabase|apikey|sb_secret|AuthApiError/i);
  assert.match(failure.message, /Continue with Google/, "and still names the way that works");
});

// ---------------------------------------------------------------------------
// T61 — a proxy chain writes the header more than once
// ---------------------------------------------------------------------------

test("a comma-separated forwarded host resolves to the host the parent used", () => {
  withPublicUrl("", () => {
    const base = publicBaseUrl(
      req({ "x-forwarded-host": "portal.example.com, internal:8090", "x-forwarded-proto": "https, http" }),
    );
    assert.equal(base, "https://portal.example.com");
  });
});

test("the first forwarded protocol wins, and only a real scheme is accepted", () => {
  withPublicUrl("", () => {
    assert.equal(
      publicBaseUrl(req({ "x-forwarded-host": "portal.example.com", "x-forwarded-proto": "https, http" })),
      "https://portal.example.com",
    );
    assert.equal(
      publicBaseUrl(req({ "x-forwarded-host": "portal.example.com", "x-forwarded-proto": "http, https" })),
      "http://portal.example.com",
    );
    assert.equal(
      publicBaseUrl(req({ "x-forwarded-host": "portal.example.com", "x-forwarded-proto": "javascript" })),
      "https://portal.example.com",
    );
  });
});

test("a forwarded host that is not a host is ignored in favour of the request's own", () => {
  withPublicUrl("", () => {
    for (const hostile of ["portal.example.com/evil", "portal.example.com@evil.example", "a b"]) {
      const base = publicBaseUrl(req({ "x-forwarded-host": hostile, host: "127.0.0.1:8090" }));
      assert.equal(base, "http://127.0.0.1:8090", hostile);
    }
  });
});

// ---------------------------------------------------------------------------
// T35 — the page she was trying to reach
// ---------------------------------------------------------------------------

test("a same-origin path survives the round trip unchanged", () => {
  for (const path of [
    "/",
    "/start",
    "/account/passkeys",
    "/f/abc",
    "/f/abc/devices/d1?days=7",
    "/join/abcdef0123456789",
    "/sign-in-help",
  ]) {
    assert.equal(safeReturnPath(path), path);
  }
});

test("a URL is not a path, and neither is a protocol-relative one", () => {
  for (const value of [
    "//evil.com",
    "///evil.com",
    "https://evil.com",
    "http://evil.com/",
    "javascript:alert(1)",
    "evil.com",
    "/\\evil.com",
    "\\\\evil.com",
    "",
    " ",
  ]) {
    assert.equal(safeReturnPath(value), "", value);
  }
});

test("an encoded separator cannot smuggle a host past the check", () => {
  for (const value of ["/%2F%2Fevil.com", "/%5Cevil.com", "/%2f%2fevil.com", "/%E0%A4%A"]) {
    assert.equal(safeReturnPath(value), "", value);
  }
});

test("control characters and absurd lengths are refused", () => {
  assert.equal(safeReturnPath("/f/abc\r\nSet-Cookie: pd_session=stolen"), "");
  assert.equal(safeReturnPath("/f/abc\u0000"), "");
  assert.equal(safeReturnPath(`/f/${"a".repeat(600)}`), "");
});

test("the sign-in machinery is not somewhere to come back to", () => {
  for (const path of [
    "/sign-in",
    "/sign-in?notice=signed-out",
    "/sign-out",
    "/auth/callback",
    "/auth/google",
    "/assets/portal.css",
    "/health",
    "/health/detail",
  ]) {
    assert.equal(safeReturnPath(path), "", path);
  }
});

test("the remembered page is HttpOnly, same-site and short-lived", () => {
  const helper = between("function signInRedirect(c)", "function consumeReturnTo(c)");
  assert.ok(RETURN_TO_COOKIE === "pd_return_to", "the cookie name lives in session.js");
  assert.match(helper, /setCookie\(c, RETURN_TO_COOKIE,/, "and is written only through the helper");
  assert.match(helper, /httpOnly: true/);
  assert.match(helper, /sameSite: "Lax"/);
  assert.match(helper, /path: "\/"/);
  assert.match(helper, /maxAge: 600/, "long enough to read an email, not enough to ambush a later sign-in");
  assert.match(helper, /safeReturnPath\(/, "and validated by the only function allowed to decide");
  // A POST has no page to come back to; remembering one would redirect into a 404 (or
  // replay a form), so only a GET is allowed to name a destination.
  assert.match(helper, /c\.req\.method === "GET"/);
});

test("every signed-out redirect remembers the page, and sign-in returns to it", () => {
  // No route spells out the redirect itself: one that did would drop the parent on /
  // and lose the link that brought her. The helper is the only place that redirects.
  const redirects = source.match(/return signInRedirect\(c\);/g) ?? [];
  assert.ok(redirects.length >= 10, `only ${redirects.length} routes remember the page`);
  // Exactly one: the helper's own redirect, which every route above reaches. A second
  // occurrence is a route that skipped the helper, and the parent loses her page.
  const raw = source.replace(/\/\*[\s\S]*?\*\//g, "").match(/c\.redirect\("\/sign-in", 303\)/g) ?? [];
  assert.equal(raw.length, 1, "a route redirects to /sign-in without remembering where it was going");
  const helper = between("function signInRedirect(c)", "function consumeReturnTo(c)");
  assert.match(helper, /return c\.redirect\("\/sign-in", 303\);/, "the helper is the one that redirects");

  const callback = routeSource("/auth/callback");
  assert.match(callback, /c\.redirect\(consumeReturnTo\(c\), 303\)/);

  // The browser-driven paths (fragment handoff, passkey) navigate themselves, so the JSON
  // answer has to carry the same destination.
  const tokenRoute = routeSource("/auth/session", "post");
  assert.match(tokenRoute, /next: consumeReturnTo\(c\)/);
  assert.match(assets, /const nextPath = async \(response\)/);
  assert.match(assets, /location\.replace\(await nextPath\(done\)\)/);
});

// ---------------------------------------------------------------------------
// Recovery, accessibility, and the invariants this file's files also carry
// ---------------------------------------------------------------------------

test("a refusal is announced, and still names the way that works", () => {
  const html = signInPage({ csrf: "t", error: ERRORS["link-expired"] });
  assert.match(html, /<div class="notice bad" role="alert">/);
  assert.match(html, /Continue with Google/);
  assert.match(html, /Use a passkey/, "and the other method, which needs no mail either");
});

test("a notice is a status, not an alert", () => {
  const html = signInPage({ csrf: "t", notice: NOTICES["signed-out"] });
  assert.match(html, /<div class="notice" role="status">/);
  assert.doesNotMatch(html, /role="alert"/, "nothing has gone wrong");
});

test("the passkeys account page still uses the server-side session lifecycle", () => {
  const route = routeSource("/account/passkeys");
  assert.match(route, /const session = await loadSession\(c\)/);
  assert.doesNotMatch(route, /readSessionCookie\(c\.req\.raw\)/);
  assert.match(route, /csrf: ensureCsrf\(c\)/);
});

test("the v0.5.3 browser label still travels with a portal session", () => {
  assert.match(sessionSource, /rpc_portal_session_start_v1/);
  assert.match(sessionSource, /p_user_agent: sessionUserAgent\(userAgent\)/);
  assert.match(sessionSource, /export function sessionUserAgent/);
  // Control characters cannot ride a user agent into the session list.
  assert.equal(sessionUserAgent("Parent\r\n<b>"), "Parent  <b>");
  assert.equal(sessionUserAgent(null), "");
});

test("the v0.5.6 live status script is still served as its own file", () => {
  assert.match(assets, /export const PORTAL_REFRESH_JS/);
  // The import line names whichever scripts the file serves; what this pins is that the
  // refresh script is imported from `assets.js` and returned by its own handler, not that
  // the destructuring list never grows (custody added one to it).
  assert.match(source, /import \{[^}]*\bPORTAL_REFRESH_JS\b[^}]*\} from "\.\.\/assets\.js"/);
  assert.match(source, /c\.header\("content-type", "text\/javascript; charset=utf-8"\);\n\s+c\.header\("cache-control", "no-store"\);\n\s+return c\.body\(PORTAL_REFRESH_JS\)/);
});
