// @ts-check
// Cookies, sessions, and the page a sign-in returns to.

import { config } from "../env.js";
import { verifyCsrfToken } from "../lib/csrf.js";
import { mailLooksBroken } from "../lib/mailHealth.js";
import {
  RETURN_TO_COOKIE,
  clientFor,
  cookieAttributes,
  encodeSession,
  newCsrfToken,
  readSessionCookie,
  refreshSession,
  safeReturnPath,
  sessionExpired,
  startPortalSession,
  touchPortalSession,
} from "../session.js";
import { deleteCookie, getCookie, setCookie } from "hono/cookie";

/**
 * Ensures a CSRF cookie exists and returns its value.
 *
 * The cookie is reissued when the value it holds is not one this instance signed, or has
 * aged out — a token from a previous deployment, or from before this instance last
 * restarted without a `PORTAL_CSRF_SECRET`. Reading it as "there is a token, use it" is how
 * an expired tab becomes a form that is refused forever: the page would keep echoing a dead
 * value and the middleware would keep rejecting it.
 *
 * `SameSite=Strict` because this cookie has no reason to travel anywhere else: it is
 * echoed back by a form on this origin and by nothing else. The session cookie next door is
 * `Lax` for a different reason (see `cookieAttributes`).
 *
 * @param {any} c
 * @returns {string}
 */
export function ensureCsrf(c) {
  /** @type {string} */
  const existing = getCookie(c, config.csrfCookie) ?? "";
  const token = existing && verifyCsrfToken(existing).ok ? existing : newCsrfToken();
  if (token !== existing) {
    setCookie(c, config.csrfCookie, token, {
      // The token is rendered into every form by the server; nothing reads this cookie with
      // JavaScript. HttpOnly keeps it out of reach if a script ever does get in.
      httpOnly: true,
      sameSite: "Strict",
      path: "/",
      secure: config.secureCookies,
      maxAge: 60 * 60 * 12,
    });
  }
  return token;
}

/**
 * Whether to offer email sign-in right now: `on` always, `off` never, `auto` until the
 * mailer has answered 429. Auto exists because Supabase exposes no way to ask whether
 * SMTP is configured, and an operator should not have to remember a switch.
 */
export function emailSignInOffered() {
  const mode = config.emailSignInMode;
  if (mode === "on") return true;
  if (mode === "off") return false;
  return !mailLooksBroken();
}

/**
 * Sends this browser to sign in, remembering the page it was trying to reach.
 *
 * Every signed-out redirect goes through here rather than spelling out
 * `c.redirect("/sign-in", 303)`: a bookmark to a device page or a link to a report used
 * to sign a parent in and then drop her on `/`, where the page she wanted is not. The
 * path is parked in `pd_return_to` for ten minutes — long enough to read an email, short
 * enough that a stale cookie cannot ambush next month's sign-in — and only
 * `safeReturnPath` may write it, so a crafted URL cannot turn sign-in into an open
 * redirect.
 *
 * @param {any} c
 */
export function signInRedirect(c) {
  const url = new URL(c.req.url);
  // Only a GET names a page that can be reopened. A POST to /start/join has no page to
  // return to, and redirecting there would replay a form — or 404, because it is a POST.
  const target = c.req.method === "GET" ? safeReturnPath(`${url.pathname}${url.search}`) : "";
  // "/" is where sign-in lands anyway; a cookie for it would only be noise.
  if (target && target !== "/") {
    // The cookie serializer encodes the value and the reader decodes it, so this is the
    // path itself — encoding it here would be encoded a second time on the wire.
    setCookie(c, RETURN_TO_COOKIE, target, {
      httpOnly: true,
      sameSite: "Lax",
      path: "/",
      secure: config.secureCookies,
      maxAge: 600,
    });
  }
  return c.redirect("/sign-in", 303);
}

/**
 * Reads and clears the page remembered by `signInRedirect`, for use after a successful
 * sign-in. Always answers with somewhere to go: "/" when nothing was remembered, the
 * value was not a safe path, or it is still sitting there after being consumed once.
 *
 * @param {any} c
 * @returns {string}
 */
export function consumeReturnTo(c) {
  const stored = getCookie(c, RETURN_TO_COOKIE) ?? "";
  if (stored) deleteCookie(c, RETURN_TO_COOKIE, { path: "/" });
  // getCookie has already decoded the value; `safeReturnPath` decides what it is worth.
  return safeReturnPath(stored) || "/";
}

/**
 * Issues the session cookie for a freshly signed-in person, after minting the
 * server-side record the cookie will name. Every sign-in path goes through here — the
 * three unrelated ways in (magic link, Google, passkey) each had their own setCookie
 * call, so a session row added to one of them would have silently not existed for the
 * others.
 */
export async function issueSessionCookie(c, session) {
  const userAgent = c.req.header("user-agent") ?? "";
  const started = session.sid ? { session } : await startPortalSession(session, userAgent);
  if (started.error) {
    // A portal that cannot record the session must not hand out an unrevocable cookie;
    // say so once, on the sign-in page, rather than failing later at an odd moment.
    throw new Error(`session start failed: ${started.error}`);
  }
  setCookie(c, config.cookieName, encodeSession(started.session), cookieAttributes(started.session));

  // One person, one account. A parent who first signed in by email and then "made it
  // easier" with Google gets a second auth user, lands on an empty portal and thinks the
  // diary is gone — the family is still attached to the first row. This moves it over.
  // Best-effort: a failure here must never block a sign-in that already succeeded.
  try {
    const client = clientFor(started.session);
    const { data, error } = await client.rpc("rpc_claim_same_email_v1");
    if (error) {
      console.warn("claim-same-email failed:", error.message);
    } else if (data?.linked) {
      console.info(`claim-same-email: moved ${data.moved} membership(s) from ${data.from}`);
    }
  } catch (error) {
    console.warn("claim-same-email threw:", error?.message ?? error);
  }

  return started.session;
}

/**
 * Loads and refreshes the session, or returns null.
 *
 * The order here is the security property, and it used to be the other way round. The
 * portal refreshed first and asked about the `portal_sessions` row afterwards, so a
 * session someone had already revoked could still exchange its refresh token for a fresh
 * access token — GoTrue knows nothing about `portal_sessions`, and a refresh is a new pair
 * of tokens with a new expiry. Asking first means a revoked row is the end of the request,
 * not something discovered after new credentials were minted.
 *
 * A transport failure while asking is not a refusal: `touchPortalSession` reports it as
 * "degraded" and the request continues, because a database blip must not sign a parent out
 * of her own portal. An answer of `ok: false` is a refusal and always ends the session.
 *
 * @param {any} c
 * @param {{touch?: (session: object) => Promise<{ok: boolean, reason?: string}>, refresh?: (token: string) => Promise<any>}} [deps]
 */
export async function loadSession(c, deps = {}) {
  // The two backend calls are parameters so the ordering below can be proven by a test
  // with fakes instead of by reading the code: "which happened first" is the security
  // property, and a source-text assertion would pass on a refactor that reordered them.
  const touch = deps.touch ?? touchPortalSession;
  const refresh = deps.refresh ?? refreshSession;

  const stored = readSessionCookie(c.req.raw);
  if (!stored) return null;

  // A cookie with no row id cannot be revoked, and the auto-upgrade that used to mint one
  // on the spot was the bug: stripping `sid` from the old unsealed cookie produced a
  // brand-new session row with no connection to the one anyone had ended. A sealed cookie
  // cannot have a field removed, but the guard stays — a payload written by a
  // half-migrated version is not a reason to hand out an unrevokable session.
  if (!stored.sid) return endSession(c, stored, "unknown");

  let session = stored;
  let check = await touch(session);
  // A definitive refusal stops the request before the refresh token is spent. This is the
  // half that matters: a session someone ended must not be able to trade its refresh token
  // for a new access token on the way out of the door.
  if (!check.ok) return endSession(c, session, check.reason ?? "expired");

  // An aged-out access token cannot even ask the question: PostgREST refuses the RPC
  // before it runs, which is a transport-shaped failure rather than a verdict. Refresh —
  // the row was asked about first, as above — and ask again with a token that works.
  if (sessionExpired(session)) {
    const refreshed = await refresh(session.refresh_token);
    // An explicit refusal ends the session here. A server that did not answer does not:
    // the cookie is neither new nor proven dead, and signing a parent out over an auth
    // blip is the failure this whole module is written to avoid.
    if (refreshed.status === "refused") return endSession(c, session, "expired");
    if (refreshed.status === "refreshed") {
      // `sid` is carried across the rotation by hand. GoTrue reissues the tokens; it has
      // never heard of the row, and an empty id here would be a session that sign-out
      // cannot reach.
      session = { ...refreshed.session, sid: stored.sid };
      check = await touch(session);
    }
  }

  if (!check.ok) return endSession(c, session, check.reason ?? "expired");
  if (session !== stored) {
    setCookie(c, config.cookieName, encodeSession(session), cookieAttributes(session));
  }
  return session;
}

/**
 * Drops the session and leaves the sign-in page a sentence.
 *
 * The cookie is deleted and the reason parked in a two-minute cookie that only
 * `/sign-in` reads, so the page cannot be made to say anything by editing a URL.
 *
 * @param {any} c
 * @param {object|null} session
 * @param {string} reason
 */
export function endSession(c, session, reason) {
  deleteCookie(c, config.cookieName, { path: "/", secure: config.secureCookies });
  setCookie(c, "pd_signed_out", reason || "expired", {
    httpOnly: true,
    sameSite: "Lax",
    path: "/",
    secure: config.secureCookies,
    maxAge: 120,
  });
  return null;
}
