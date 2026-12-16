// @ts-check
/**
 * The OAuth authorization-code flow, with PKCE, held on the server.
 *
 * Two things are true at once about the Google round trip, and the old implementation only
 * respected one of them:
 *
 *   1. The tokens must never reach page JavaScript. The implicit flow put an access token
 *      and a refresh token in the URL fragment and asked the browser to post them back,
 *      which is a bearer credential in a place every extension, screenshot and history
 *      entry can see. (`R9-PT-02`.)
 *   2. The code that comes back must be spendable by *this* browser only. Otherwise a link
 *      an attacker can cause to be opened signs the victim into the attacker's account —
 *      login CSRF — or fixes their session to an account the attacker owns.
 *
 * PKCE answers the second without a `state` parameter in the URL: the verifier never leaves
 * this process, and GoTrue refuses to exchange a code whose S256 challenge does not hash to
 * the verifier it is handed. A code minted for somebody else's browser therefore cannot be
 * spent here, and a code minted for this browser cannot be spent anywhere else.
 *
 * The verifier is remembered in a sealed, HttpOnly, `SameSite=Lax` cookie that lives for ten
 * minutes and is deleted the instant a callback reads it — so the flow is single-use, and
 * "the state does not match" is simply "there is no flow here".
 *
 * Why not a `state` query parameter, which is the textbook answer? Because GoTrue owns the
 * `state` it round-trips through the provider: it mints its own, keeps its own map of flows,
 * and never echoes a caller's value back to the callback. A portal-side `state` in the URL
 * would be a value we wrote and never got to compare. The cookie is the state, and it is a
 * strictly better one — HttpOnly, single-use, and bound to the challenge GoTrue enforces.
 */

import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import { authCookieName, cookieKey } from "../env.js";
import { openPayload, sealPayload } from "./session-seal.js";

/** Ten minutes: long enough for a password manager and a second factor, short enough to rot. */
export const FLOW_TTL_SECONDS = 600;

/**
 * The cookie a pending flow lives in.
 *
 * `__Host-` on an https deployment (see `env.authCookieName`), which is the prefix that
 * stops a sibling subdomain writing it. Computed once, like every other cookie name.
 */
export const OAUTH_FLOW_COOKIE = authCookieName("pd_oauth_state");

/**
 * `SameSite=Lax`, deliberately: the callback arrives as a top-level navigation *from
 * accounts.google.com*, and a `Strict` cookie is not sent with it. That navigation is the
 * one request this cookie exists for.
 */
export const OAUTH_FLOW_COOKIE_ATTRIBUTES = Object.freeze({
  httpOnly: true,
  sameSite: "Lax",
  path: "/",
  maxAge: FLOW_TTL_SECONDS,
});

const AAD = `oauth|${OAUTH_FLOW_COOKIE}`;

/**
 * A fresh flow: a verifier that stays here, the challenge that travels, and the moment it
 * was issued (so an old cookie cannot be replayed after a deployment restart).
 */
export function newOauthFlow(now = Date.now()) {
  // 32 random bytes, base64url — within PKCE's 43..128 character range, and with no
  // character that needs escaping in a form or a URL.
  const pkceMaterial = randomBytes(32).toString("base64url");
  return {
    verifier: pkceMaterial,
    challenge: codeChallenge(pkceMaterial),
    issuedAt: Math.floor(now / 1000),
  };
}

/** S256: the challenge method GoTrue is asked for, and the only one worth asking for. */
/** @param {string} verifier */
export function codeChallenge(verifier) {
  return createHash("sha256").update(verifier, "ascii").digest("base64url");
}

/** @param {{verifier: string, challenge: string, issuedAt: number}} flow */
export function sealFlow(flow) {
  return sealPayload(flow, cookieKey("oauth"), AAD);
}

/**
 * Opens a pending flow, or answers null.
 *
 * Null covers every reason a callback has nothing to spend: no cookie, a cookie from another
 * deployment, a tampered one, and one older than the window. The caller treats them all the
 * same, because the visitor can do the same thing about all of them.
 *
 * @param {string} value
 * @param {number} [now]
 * @returns {{verifier: string, challenge: string, issuedAt: number}|null}
 */
export function openFlow(value, now = Date.now()) {
  const flow = openPayload(value, cookieKey("oauth"), AAD);
  if (!flow || typeof flow.verifier !== "string") return null;
  if (typeof flow.issuedAt !== "number") return null;
  // The cookie's own max-age is a browser's promise; this is ours, and a browser is free to
  // keep a cookie past it.
  if (Math.floor(now / 1000) - flow.issuedAt > FLOW_TTL_SECONDS) return null;
  if (flow.verifier.length < 43 || flow.verifier.length > 128) return null;
  if (flow.challenge !== codeChallenge(flow.verifier)) return null;
  return flow;
}

/**
 * Constant-time comparison for two base64url strings of possibly different length.
 *
 * Nothing in this module decides anything by comparing secrets supplied by a request today —
 * the verifier is spent at GoTrue, which is the point of PKCE — but a future caller will,
 * and a comparison that leaks timing is the kind of thing that gets copied.
 *
 * @param {string} a @param {string} b
 */
export function sameSecret(a, b) {
  const left = Buffer.from(String(a ?? ""), "utf8");
  const right = Buffer.from(String(b ?? ""), "utf8");
  if (left.length !== right.length) return false;
  return timingSafeEqual(left, right);
}
