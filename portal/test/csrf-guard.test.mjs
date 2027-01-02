// @ts-check
// The one CSRF decision, and the proof that it is the only one.
//
// Twenty-five copies of `formValue(c, "csrf") !== getCookie(c, config.csrfCookie)` used to
// live in thirteen route modules. Every copy had the same two holes — no cookie and no
// field compared equal, so a request carrying *neither* passed, and none of them looked at
// `Origin` or `Sec-Fetch-Site` — and a route that forgot the line was simply unprotected.
//
// The decision is now `lib/csrf.js` (pure: token minting, verification, provenance,
// refusal destination) applied by one middleware (`routes/middleware.js` `csrfGuard`). This
// file pins three things: the decision itself, the wiring that makes it unavoidable, and
// the absence of the old copies.

import assert from "node:assert/strict";
import test from "node:test";

import {
  CSRF_CLOCK_SKEW_MS,
  CSRF_EXEMPT,
  CSRF_TOKEN_TTL_MS,
  csrfTokensMatch,
  csrfVerdict,
  formErrorTarget,
  formRefusalPath,
  newCsrfToken,
  verifyCsrfToken,
} from "../src/lib/csrf.js";
import {
  functionSource,
  handlersBundle,
  indexSource,
  routes,
} from "./source-bundle.mjs";

const ORIGIN = "https://portal.example.org";

/** @param {string} token */
const cookie = (token) => token;

test("a token this instance minted verifies, and carries its own issue time", () => {
  const now = Date.now();
  const token = newCsrfToken(now);
  assert.match(token, /^pd1\.[0-9a-z]+\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{43}$/);
  assert.deepEqual(verifyCsrfToken(token, now), { ok: true });
  assert.deepEqual(verifyCsrfToken(token, now + CSRF_TOKEN_TTL_MS), { ok: true }, "the last second still counts");
});

test("a token that is past its life is refused, and says so", () => {
  const now = Date.now();
  const token = newCsrfToken(now);
  assert.deepEqual(verifyCsrfToken(token, now + CSRF_TOKEN_TTL_MS + 1), { ok: false, reason: "expired" });
});

test("a token minted in the future is a forgery attempt, not a clock to trust", () => {
  const now = Date.now();
  const token = newCsrfToken(now + CSRF_CLOCK_SKEW_MS + 60_000);
  assert.deepEqual(verifyCsrfToken(token, now), { ok: false, reason: "expired" });
  // A clock a few seconds behind is ordinary; a token from twenty minutes ahead is not.
  const near = newCsrfToken(now + 5_000);
  assert.deepEqual(verifyCsrfToken(near, now), { ok: true });
});

test("a tampered payload or signature fails, and the two are told apart in the reason", () => {
  const now = Date.now();
  const token = newCsrfToken(now);
  const [version, issued, nonce, signature] = token.split(".");

  const flipped = [...signature];
  flipped[0] = flipped[0] === "A" ? "B" : "A";
  assert.deepEqual(verifyCsrfToken([version, issued, nonce, flipped.join("")].join("."), now), {
    ok: false,
    reason: "signature",
  });
  // Re-using the signature for a different nonce is the same refusal: the MAC covers the
  // payload, so a signature cannot be moved to another token.
  assert.equal(verifyCsrfToken([version, issued, "AAAAAAAAAAAA", signature].join("."), now).ok, false);
  // Shape failures are separated so a log can say which one happened.
  for (const bad of ["", "pd2.x.y.z", "pd1.x.y", token.replaceAll(".", "")]) {
    assert.deepEqual(verifyCsrfToken(bad, now), { ok: false, reason: "shape" }, bad);
  }
});

test("the token comparison is constant-time, and empty never matches", () => {
  // The bypass this replaces: `"" === ""` was true, so a request with no cookie and no
  // field passed every inline copy of the check.
  assert.equal(csrfTokensMatch("", ""), false);
  assert.equal(csrfTokensMatch(/** @type {any} */ (undefined), /** @type {any} */ (undefined)), false);
  assert.equal(csrfTokensMatch("", "pd1.a.b.c"), false);
  assert.equal(csrfTokensMatch("pd1.a.b.c", ""), false);
  assert.equal(csrfTokensMatch("abc", "abc"), true);
  // Different lengths cannot be compared by timingSafeEqual, so they are refused outright
  // rather than truncating one side.
  assert.equal(csrfTokensMatch("abc", "abcd"), false);
  assert.equal(csrfTokensMatch("abcd", "abc"), false);
});

/** @param {{site?: string, origin?: string, supplied?: string, cookieToken?: string, now?: number}} o */
function verdict({ site = "", origin = "", supplied = "", cookieToken: c = "", now = Date.now() }) {
  const headers = new Headers();
  if (site) headers.set("sec-fetch-site", site);
  if (origin) headers.set("origin", origin);
  return csrfVerdict({
    method: "POST",
    path: "/f/f1/devices/d1/policy",
    headers,
    canonicalOrigin: ORIGIN,
    suppliedToken: supplied,
    cookieToken: c,
    now,
  });
}

test("a same-origin form with a good token is the ordinary case", () => {
  const token = newCsrfToken();
  assert.deepEqual(verdict({ site: "same-origin", origin: ORIGIN, supplied: token, cookieToken: cookie(token) }), {
    ok: true,
  });
  // `Sec-Fetch-Site: none` is a typed URL or a bookmark, which is not a cross-site request.
  assert.deepEqual(verdict({ site: "none", supplied: token, cookieToken: token }), { ok: true });
  // No provenance headers at all is a non-browser client — curl, a release script, a test
  // harness. It is judged on the token, which is still unforgeable without the cookie.
  assert.deepEqual(verdict({ supplied: token, cookieToken: token }), { ok: true });
});

test("cross-site, same-site and a named foreign Origin are all refused", () => {
  const token = newCsrfToken();
  // A sibling subdomain is a different origin with the same registrable domain: exactly
  // the position somebody who owns a neighbouring name wants to be in.
  assert.deepEqual(verdict({ site: "same-site", supplied: token, cookieToken: token }), {
    ok: false,
    reason: "origin",
  });
  assert.deepEqual(verdict({ site: "cross-site", supplied: token, cookieToken: token }), {
    ok: false,
    reason: "origin",
  });
  assert.deepEqual(
    verdict({ site: "same-origin", origin: "https://evil.example", supplied: token, cookieToken: token }),
    { ok: false, reason: "origin" },
  );
  // A sandboxed document or a local file names no site, so it cannot be this one.
  assert.deepEqual(verdict({ origin: "null", supplied: token, cookieToken: token }), {
    ok: false,
    reason: "origin",
  });
});

test("the default port is the same origin written out", () => {
  const token = newCsrfToken();
  // A proxy that rewrites `:443` in one header and not the other must not refuse every
  // form on the page.
  assert.deepEqual(verdict({ site: "same-origin", origin: "https://portal.example.org:443", supplied: token, cookieToken: token }), {
    ok: true,
  });
  assert.deepEqual(verdict({ origin: "http://portal.example.org:80", supplied: token, cookieToken: token }), {
    ok: false,
    reason: "origin",
  }, "a different scheme is a different origin");
});

test("the central allowlist, not a copied public URL, decides accepted Origins", () => {
  const token = newCsrfToken();
  /** @param {string} origin @param {string} [canonicalOrigin] */
  const accepted = (origin, canonicalOrigin = "https://other.example.org") => csrfVerdict({
    method: "POST",
    path: "/sign-out",
    headers: new Headers({ origin, "sec-fetch-site": "same-origin" }),
    canonicalOrigin,
    allowedHosts: new Set(["portal.example.org"]),
    allowedSchemes: ["https"],
    suppliedToken: token,
    cookieToken: token,
  });
  assert.deepEqual(accepted("https://portal.example.org"), { ok: true });
  assert.deepEqual(accepted("https://evil.example.org", "https://portal.example.org"), { ok: false, reason: "origin" });
  assert.deepEqual(accepted("https://user:pass@portal.example.org", "https://portal.example.org"), { ok: false, reason: "origin" });
});

test("a missing or mismatched token is refused even with perfect provenance", () => {
  const token = newCsrfToken();
  assert.deepEqual(verdict({ site: "same-origin", origin: ORIGIN, cookieToken: token }), {
    ok: false,
    reason: "token",
  });
  assert.deepEqual(verdict({ site: "same-origin", origin: ORIGIN, supplied: "pd1.x.y.z" }), {
    ok: false,
    reason: "token",
  });
  // Two different tokens: the double-submit property is that they must be one value.
  assert.deepEqual(verdict({ site: "same-origin", supplied: newCsrfToken(), cookieToken: token }), {
    ok: false,
    reason: "token",
  });
});

test("an expired token is reported as expired, not as an attack", () => {
  const now = Date.now();
  const token = newCsrfToken(now - CSRF_TOKEN_TTL_MS - 1000);
  assert.deepEqual(verdict({ site: "same-origin", supplied: token, cookieToken: token }), {
    ok: false,
    reason: "expired",
  });
});

// ---------------------------------------------------------------------------
// Wiring: one guard, before any route
// ---------------------------------------------------------------------------

test("the guard is a global middleware, and it runs before every route is matched", () => {
  const source = indexSource();
  const guard = source.indexOf('app.use("*", csrfGuard)');
  const protectedRoute = source.indexOf('app.get("/assets/portal.css"');

  assert.ok(guard > 0, "csrfGuard is registered");
  assert.ok(protectedRoute > 0, "the file registers protected routes at all");
  assert.ok(guard < protectedRoute, "the guard is applied before protected routes");
  // The token arrives in the body, so the body parser has to be first. Reading the body
  // inside the guard would mean two parsers and one of them unbounded.
  assert.ok(
    source.indexOf('app.use("*", parseFormBody)') < guard,
    "parseFormBody precedes the guard",
  );
  // And host pinning comes before both: a request addressed to a hostname this portal does
  // not serve must not reach a body parser at all.
  assert.ok(source.indexOf('app.use("*", hostGuard)') < source.indexOf('app.use("*", parseFormBody)'));
});

test("no route module carries a token comparison of its own", () => {
  const all = handlersBundle();
  assert.equal(
    (all.match(/formValue\(c,\s*"csrf"\)/g) ?? []).length,
    0,
    "the comparison belongs to lib/csrf.js, applied by one middleware",
  );
  // Two modules may name the cookie, and only two: the guard reads it to compare, and
  // `ensureCsrf` mints it. Any third is a route that decided for itself.
  const readers = all
    .split(/^\/\/ ==== /m)
    .filter((section) => /getCookie\(c,\s*config\.csrfCookie\)/.test(section))
    .map((section) => section.split("\n")[0].replace(/\s*=+$/, "").trim())
    .sort();
  assert.deepEqual(readers, ["src/routes/middleware.js", "src/routes/session-cookie.js"]);
  // The middleware is the only place that names them, and it must actually do it.
  const guard = functionSource("csrfGuard");
  assert.match(guard, /csrfVerdict\(/);
  assert.match(guard, /getCookie\(c, config\.csrfCookie\)/);
});

test("only the attestation route is exempt, because it has no cookie jar", () => {
  assert.equal(CSRF_EXEMPT.length, 1);
  assert.ok(CSRF_EXEMPT[0].test("/attest"));
  assert.ok(CSRF_EXEMPT[0].test("/attest/challenge"));
  // A phone enrolling itself posts a certificate chain; it has no browser, no session and
  // nothing to protect with a double-submit token. Everything else a browser can reach is
  // covered, and a new path must not quietly join this list.
  for (const path of ["/sign-in", "/f/f1", "/auth/callback", "/sign-out", "/account/sessions"]) {
    assert.equal(CSRF_EXEMPT.some((shape) => shape.test(path)), false, path);
  }
});

test("every mutating route has a page to refuse a stale token on", () => {
  // `formErrorTarget` returning null means the guard has nowhere to send the parent and
  // answers a 403 page instead. That is right for a JSON endpoint and wrong for every form,
  // so the routes are walked rather than trusted: a new POST that nobody gave a destination
  // fails here.
  // Endpoints that answer JSON to the portal's own script rather than rendering a page: a
  // stale token is a 403 the script reports, because there is no page to send the parent
  // back to. The registration proxy is here for the same reason as `/auth/session` — the
  // caller is `portal-auth.js`, which reads a status code.
  const jsonEndpoints = new Set([
    "/auth/session",
    "/account/passkeys/registration",
    "/account/passkeys/registration/verify",
    "/account/passkeys/step-up/options",
    "/account/passkeys/step-up",
  ]);
  /** @type {Record<string, string>} */
  const sample = {
    familyId: "f1",
    deviceId: "d1",
    requestId: "r1",
    alertId: "a1",
    userId: "u1",
    profileId: "p1",
    id: "s1",
  };

  let checked = 0;
  for (const entry of routes()) {
    if (!["post", "put", "patch", "delete"].includes(entry.method)) continue;
    if (CSRF_EXEMPT.some((shape) => shape.test(entry.path))) continue;
    if (jsonEndpoints.has(entry.path)) continue;
    const path = entry.path.replace(/:(\w+)/g, (_, name) => sample[name] ?? "x1");
    const target = formErrorTarget({ path });
    assert.ok(target, `${entry.method.toUpperCase()} ${entry.path} has no refusal page`);
    assert.match(target.path, /^\//, `${entry.path} must return to a path on this site`);
    assert.doesNotMatch(target.path, /\/\//, `${entry.path} must not redirect off-site`);
    checked += 1;
  }
  assert.ok(checked >= 20, `the walk covered the routes at all (saw ${checked})`);
});

test("a refused Release 0.3 form returns to the page that draws it", () => {
  // The release controls are one page reached from two shapes of URL: the pause is at family
  // level, the ask and the rung hang off a device. Both belong on /autonomy, which is where
  // the control the parent pressed actually is; the family overview and the device page do
  // not draw an ask form at all.
  const pause = formErrorTarget({ path: "/f/f1/pause" });
  const pauseEnd = formErrorTarget({ path: "/f/f1/pause/end" });
  const media = formErrorTarget({ path: "/f/f1/devices/d1/media" });
  const trust = formErrorTarget({ path: "/f/f1/devices/d1/trust-level" });
  for (const [name, target] of [["pause", pause], ["end", pauseEnd], ["media", media], ["trust", trust]]) {
    assert.ok(target, `${name} must have a refusal page at all`);
    assert.equal(target.path, "/f/f1/autonomy", `${name} must return to the release page`);
  }
  // The device page is still right for everything else drawn on it.
  const restore = formErrorTarget({ path: "/f/f1/devices/d1/restore-code" });
  assert.ok(restore);
  assert.equal(restore.path, "/f/f1/devices/d1");
});

test("the refusal destination keeps the page and appends the reason", () => {
  assert.equal(formRefusalPath("/f/f1"), "/f/f1?error=session");
  assert.equal(formRefusalPath("/f/f1", "alert-expired"), "/f/f1?error=alert-expired");
  // The query string is not a place to put anything the caller wrote: a reason outside a
  // known key is replaced by the generic one rather than reflected.
  assert.equal(formRefusalPath("/f/f1", "not a reason"), "/f/f1?error=session");
  assert.equal(formRefusalPath("//evil.example"), "/");
});
