// @ts-check
// The CSRF decision, and where a refused form goes back to.
//
// One rule, one place. Every mutating request used to carry its own
// `formValue(c, "csrf") !== getCookie(c, config.csrfCookie)` — twenty-five copies of one
// idiom, each of which had the same two defects: an absent cookie and an absent field
// compare as `undefined === undefined`, so a request carrying *no* token passed, and none
// of them looked at `Origin` or `Sec-Fetch-Site` at all. A route that forgot the line was
// simply unprotected, and nothing said so.
//
// This module is the pure half: parsing and verifying a token, judging a request's
// provenance, and naming the page a refused form belongs on. `csrfGuard` in
// routes/middleware.js is the middleware that applies it; keeping the decision here means
// it can be tested without a server, a session, or a database.
//
// The token is a signed double-submit value:
//
//     pd1.<issued-at base36>.<nonce base64url>.<HMAC-SHA256 base64url>
//
// The MAC makes the token unforgeable without the server's key, and the timestamp makes
// "expired" a real answer rather than "the cookie is still there". The cookie is what ties
// the token to this browser; the comparison is constant-time.

import { config } from "../env.js";
import { isAllowedHost, validatePublicUrl } from "./public-url.js";
import { timeRequestReturnTarget } from "./ux-helpers.js";
import { formErrorPath, SESSION_EXPIRED } from "./portal-controls.js";
import { createHmac, randomBytes, timingSafeEqual } from "node:crypto";

/** A token older than this is refused, whether or not the cookie still carries it. */
export const CSRF_TOKEN_TTL_MS = 12 * 60 * 60 * 1000;
/** A clock that is slightly behind is not an attack; one far ahead is a forgery attempt. */
export const CSRF_CLOCK_SKEW_MS = 5 * 60 * 1000;

const TOKEN_VERSION = "pd1";

/**
 * Paths that carry no browser session and therefore no CSRF token.
 *
 * `/attest` is a phone enrolling itself: it has no cookie jar, it is rate-limited, and it
 * stores nothing (`routes/attest.js` owns its own body cap). Everything else that mutates
 * is browser-reachable and is covered.
 */
export const CSRF_EXEMPT = [/^\/attest(?:\/challenge)?$/];

/** @param {string} payload */
function mac(payload) {
  return createHmac("sha256", config.csrfKey).update(payload).digest("base64url");
}

/**
 * A fresh token, signed with this instance's key.
 * @param {number} [now]
 * @returns {string}
 */
export function newCsrfToken(now = Date.now()) {
  const issued = Math.floor(now).toString(36);
  const nonce = randomBytes(12).toString("base64url");
  const payload = `${TOKEN_VERSION}.${issued}.${nonce}`;
  return `${payload}.${mac(payload)}`;
}

/**
 * Whether a token is one this instance signed, and still fresh.
 *
 * A malformed value, a MAC that does not verify, and a timestamp outside the window are
 * all the same answer to the caller — the form is stale and has to be re-rendered — but
 * they are not the same to a log, so the reason is returned.
 *
 * @param {string} token
 * @param {number} [now]
 * @returns {{ok: true} | {ok: false, reason: "shape"|"signature"|"expired"}}
 */
export function verifyCsrfToken(token, now = Date.now()) {
  const parts = String(token ?? "").split(".");
  if (parts.length !== 4 || parts[0] !== TOKEN_VERSION) return { ok: false, reason: "shape" };
  const [, issued, nonce, signature] = parts;
  const issuedAt = Number.parseInt(issued, 36);
  if (!Number.isFinite(issuedAt) || nonce.length < 8 || !signature) {
    return { ok: false, reason: "shape" };
  }
  const expected = Buffer.from(mac(`${TOKEN_VERSION}.${issued}.${nonce}`));
  const supplied = Buffer.from(signature);
  if (expected.length !== supplied.length || !timingSafeEqual(expected, supplied)) {
    return { ok: false, reason: "signature" };
  }
  const age = Number(now) - issuedAt;
  if (age > CSRF_TOKEN_TTL_MS) return { ok: false, reason: "expired" };
  // A token minted in the future is a token this instance did not mint (or a clock that
  // has jumped backwards past the point where old tokens would still be valid).
  if (age < -CSRF_CLOCK_SKEW_MS) return { ok: false, reason: "expired" };
  return { ok: true };
}

/**
 * Whether the submitted token is the one this browser was issued.
 *
 * Constant-time, equal-length only, and empty never matches — including
 * `"" === ""`, which is the bypass that made every inline copy of this check wrong when
 * the request carried neither cookie nor field.
 *
 * @param {string} supplied
 * @param {string} expected
 * @returns {boolean}
 */
export function csrfTokensMatch(supplied, expected) {
  const a = String(supplied ?? "");
  const b = String(expected ?? "");
  if (a.length === 0 || b.length === 0) return false;
  const left = Buffer.from(a);
  const right = Buffer.from(b);
  if (left.length !== right.length) return false;
  return timingSafeEqual(left, right);
}

/**
 * The verdict on one mutating request.
 *
 * Provenance first: `Sec-Fetch-Site` and `Origin` are what say the request came from this
 * portal's own pages. `same-site` is refused as well as `cross-site` — a sibling subdomain
 * is a different origin with a shared registrable domain, which is exactly the position an
 * attacker who owns `blog.example.org` wants to be in against `portal.example.org`.
 *
 * The token second. A browser that sends no `Origin` and no `Sec-Fetch-Site` (an old
 * client, a test harness, `curl`) is judged on the token alone: the double-submit value is
 * still unforgeable without the cookie, and refusing every non-browser client would break
 * the release scripts without protecting anyone.
 *
 * @param {{method: string, path: string, headers: Headers, canonicalOrigin: string,
 *   allowedHosts?: Set<string>|string[], allowedSchemes?: string[],
 *   suppliedToken: string, cookieToken: string, now?: number}} request
 * @returns {{ok: true} | {ok: false, reason: "origin"|"token"|"expired"}}
 */
export function csrfVerdict({
  headers,
  canonicalOrigin,
  allowedHosts,
  allowedSchemes = ["https"],
  suppliedToken,
  cookieToken,
  now = Date.now(),
}) {
  const site = String(headers.get("sec-fetch-site") ?? "").trim().toLowerCase();
  if (site && site !== "same-origin" && site !== "none") return { ok: false, reason: "origin" };

  const origin = String(headers.get("origin") ?? "").trim();
  if (origin && !sameOrigin(origin, canonicalOrigin, allowedHosts, allowedSchemes)) {
    return { ok: false, reason: "origin" };
  }

  if (!csrfTokensMatch(suppliedToken, cookieToken)) return { ok: false, reason: "token" };
  const signature = verifyCsrfToken(cookieToken, now);
  if (!signature.ok) return { ok: false, reason: "expired" };
  return { ok: true };
}

/** @param {string} origin @param {string} canonical @param {Set<string>|string[]|undefined} allowedHosts @param {string[]} allowedSchemes */
function sameOrigin(origin, canonical, allowedHosts, allowedSchemes) {
  const folded = foldOrigin(origin);
  if (!folded) return false;
  if (allowedHosts) {
    const url = new URL(origin);
    if (
      url.username ||
      url.password ||
      url.pathname !== "/" ||
      url.search ||
      url.hash ||
      !isAllowedHost(url.host, allowedHosts)
    ) return false;
    return validatePublicUrl(folded, { allowedHosts, allowedSchemes });
  }
  return folded === foldOrigin(canonical);
}

/** @param {string} value */
function foldOrigin(value) {
  try {
    const url = new URL(String(value ?? ""));
    // The default port is the same origin written out: `https://a.example:443` is
    // `https://a.example`, and a proxy that rewrites one but not the other must not turn
    // every form on the page into a refusal.
    return url.origin.replace(/:(?:443|80)$/, "");
  } catch {
    return "";
  }
}

/**
 * The page a refused form goes back to, and the sentence it carries.
 *
 * The route modules used to compute this themselves, beside their own token check, which
 * is why the copy of the check and the copy of the destination always had to be read
 * together. With one middleware the destination is one table, and the table has to answer
 * for every mutating route — `portal/test/csrf-guard.test.mjs` walks the routes registered
 * in `index.js` and fails when one is not covered, so a new form cannot silently fall back
 * to a 403 page.
 *
 * `null` means "there is no page to go back to" — a JSON endpoint, or a path this table
 * does not know. The guard answers those with a 403 instead of inventing a redirect.
 *
 * @param {{path: string, field?: (name: string) => string, referer?: string, baseUrl?: string}} request
 * @returns {{path: string, code: string} | null}
 */
export function formErrorTarget({ path, field = () => "", referer = "", baseUrl = "" }) {
  for (const [shape, target] of SIMPLE_TARGETS) {
    if (shape.test(path)) return { path: target(), code: SESSION_EXPIRED };
  }

  const familyLevel = /^\/f\/([^/]+)\/time-requests\/[^/]+$/.exec(path);
  if (familyLevel) {
    return { path: answerTarget(familyLevel[1], field, referer, baseUrl), code: SESSION_EXPIRED };
  }

  const device = /^\/f\/([^/]+)\/devices\/([^/]+)(?:\/(.*))?$/.exec(path);
  if (device) return deviceTarget(device, field, referer, baseUrl);

  const family = /^\/f\/([^/]+)(?:\/(.*))?$/.exec(path);
  if (family) return familyTarget(family);

  return null;
}

/**
 * Targets that do not depend on anything in the body.
 * @type {Array<[RegExp, () => string]>}
 */
const SIMPLE_TARGETS = [
  [/^\/sign-in$/, () => "/sign-in"],
  [/^\/auth\/magic-link$/, () => "/sign-in"],
  // The magic-link button. A stale token here is not an expired form on a page the parent
  // can reload — the link's token is spent once — so the answer is the sign-in page, which
  // is where a fresh link is asked for.
  [/^\/auth\/callback$/, () => "/sign-in"],
  [/^\/sign-out$/, () => "/sign-out"],
  [/^\/start\/(?:family|join)$/, () => "/start"],
  [/^\/account\/sessions(?:\/|$)/, () => "/account/sessions"],
  [/^\/docs\/provisioning$/, () => "/docs/provisioning"],
];

/**
 * @param {RegExpExecArray} match
 * @param {(name: string) => string} field
 * @param {string} referer
 * @param {string} baseUrl
 */
function deviceTarget([, familyId, deviceId, rest = ""], field, referer, baseUrl) {
  const devicePath = `/f/${familyId}/devices/${deviceId}`;

  // `/f/:familyId/devices/provision-qr` has no device id in it; the third segment is the
  // action. Read as a device it would redirect to a page about a phone called
  // "provision-qr", which is a 404 a parent reaches by leaving a tab open.
  if (deviceId === "provision-qr") return { path: `/f/${familyId}/devices/provision-qr`, code: SESSION_EXPIRED };

  if (rest === "sync") return { path: devicePath, code: "sync-request-expired" };
  if (rest === "policy") return { path: policyPageTarget(devicePath, field), code: SESSION_EXPIRED };
  if (rest === "calendar") return { path: `${devicePath}/calendar`, code: SESSION_EXPIRED };
  // A capture ask and a rung are drawn on the family's Release 0.3 page, not on the phone's
  // own page: sending a stale form to the device page would land the parent somewhere the
  // control they just pressed does not exist.
  if (rest === "media" || rest === "trust-level") {
    return { path: `/f/${familyId}/autonomy`, code: SESSION_EXPIRED };
  }
  if (rest.startsWith("time-requests/")) {
    return { path: answerTarget(familyId, field, referer, baseUrl), code: SESSION_EXPIRED };
  }
  // capture, restore-code, breakglass, commands, sneakernet/*, remove: every one of these
  // forms is drawn on the phone's own page.
  return { path: devicePath, code: SESSION_EXPIRED };
}

/**
 * Which half of the policy editor the parent was using. A stale token on the advanced form
 * that reloaded the limits page is a page she never opened, and an advanced edit she loses.
 *
 * @param {string} devicePath
 * @param {(name: string) => string} field
 */
function policyPageTarget(devicePath, field) {
  const section = String(field("section") ?? "").trim();
  const rawBody = String(field("raw_body") ?? "").trim();
  if (section === "schedules") return `${devicePath}/policy?tab=schedules`;
  if (section === "safety") return `${devicePath}/policy?tab=safety`;
  if (section === "collection") return `${devicePath}/policy?tab=collection`;
  // The raw box only exists on the Data & device / advanced page, so a raw publish returns there.
  return section === "advanced" || rawBody !== "" ? `${devicePath}/policy/advanced` : `${devicePath}/policy`;
}

/**
 * The page a child's request was answered from: Requests, or the phone that asked.
 * `timeRequestReturnTarget` narrows it to those two and nothing else.
 *
 * @param {string} familyId
 * @param {(name: string) => string} field
 * @param {string} referer
 * @param {string} baseUrl
 */
function answerTarget(familyId, field, referer, baseUrl) {
  return timeRequestReturnTarget({
    returnTo: String(field("return_to") ?? ""),
    referer,
    familyId,
    baseUrl,
  });
}

/**
 * @param {RegExpExecArray} match
 */
function familyTarget([, familyId, rest = ""]) {
  const household = /^household(?:\/|$)/.test(rest);
  if (household) return { path: `/f/${familyId}/household`, code: SESSION_EXPIRED };
  // The family pause's two forms live on the Release 0.3 page. The overview draws a copy of
  // the start form too, but the page that explains why a refusal happened is the one with
  // both the start and the end control on it.
  if (/^pause(?:\/end)?$/.test(rest)) return { path: `/f/${familyId}/autonomy`, code: SESSION_EXPIRED };
  // The custody pages draw their own forms, and every one of them is about the keys, so a
  // stale token belongs back on the key registry rather than on the overview.
  if (/^custody(?:\/|$)/.test(rest)) return { path: `/f/${familyId}/custody/keys`, code: SESSION_EXPIRED };
  if (/^alerts\/[^/]+\/ack$/.test(rest)) return { path: `/f/${familyId}/reports`, code: "alert-expired" };
  // invite, home, home/clear, delete, pairing-code, and anything else at family level: the
  // overview is the page that draws those forms.
  return { path: `/f/${familyId}`, code: SESSION_EXPIRED };
}

/**
 * The redirect a refused form gets.
 *
 * @param {string} path
 * @param {string} [code]
 * @returns {string}
 */
export function formRefusalPath(path, code = SESSION_EXPIRED) {
  return formErrorPath(path, code);
}
