// @ts-check
// Session handling: cookie in, Supabase session out.
//
// Tokens live only in an HttpOnly cookie — never in localStorage, never in the
// page. The portal reads and writes through the caller's own JWT so RLS decides
// everything; it holds no service-role key at all.
//
// §13.11: each cookie also names a row in `portal_sessions`, and every request checks
// it. Tokens still travel in the cookie; the row is what makes them revocable, which is
// the difference between "sign out" and "sign out everywhere". The check fails *open* on
// a transport error — a database blip must not sign a parent out of her own portal — but
// fails closed on an explicit refusal.

import { createClient } from "@supabase/supabase-js";
import { config } from "./env.js";
import { safeInternalFetch } from "./lib/safe-internal-fetch.js";
import { requestIdHeaders } from "./lib/request-context.js";
import { openPayload, sealPayload } from "./lib/session-seal.js";

const enc = new TextEncoder();

/** @param {unknown} value */
export function sessionUserAgent(value) {
  return String(value ?? "")
    .replace(/[\u0000-\u001f\u007f]/g, " ")
    .trim()
    .slice(0, 200);
}

/** @param {object} session */
/**
 * One shape, whoever produced the session.
 *
 * Supabase hands back `{access_token, refresh_token, expires_at, user: {email, id}}`
 * from `verifyOtp`, `exchangeCodeForSession`, and `signInWithPassword`, while a refresh
 * (below) builds the portal's flat `{…, email, user_id}`. Storing both meant a parent
 * who had just signed in — including with Google — saw no email and no "Sign out" in
 * the header until the first hourly refresh quietly rewrote the cookie, and any code
 * reading `session.user_id` read "" in the meantime.
 */
export function normaliseSession(session) {
  if (!session) return session;
  return {
    access_token: session.access_token,
    refresh_token: session.refresh_token,
    expires_at: session.expires_at,
    email: session.email ?? session.user?.email ?? "",
    user_id: session.user_id ?? session.user?.id ?? "",
    // The server-side record this cookie names. Empty on a cookie issued before
    // portal_sessions existed; loadSession upgrades those on first use.
    sid: session.sid ?? "",
  };
}

/**
 * What a session cookie looks like on the wire.
 *
 * `encodeSession` seals, `decodeSession` opens, and the associated data names the purpose
 * and the cookie's own name: a sealed payload lifted out of this cookie and pasted into
 * another one fails to authenticate, and so does one moved between deployments with
 * different keys. Nothing about the tokens is readable in the value any more — which is
 * also why the shape of the cookie cannot be used to argue about what is inside it.
 *
 * There is no unsealed path. An unsigned cookie from a previous version does not decode,
 * which is the intended outcome: the old format let anyone who could write a cookie choose
 * which `portal_sessions` row it named, and honouring one "just until everyone has signed
 * in again" would leave exactly that hole open for as long as the code shipped.
 *
 * @param {object} session
 */
export function encodeSession(session) {
  return sealPayload(normaliseSession(session), config.sessionKey, sessionAad());
}

/** @param {string} value */
export function decodeSession(value) {
  const parsed = openPayload(value, config.sessionKey, sessionAad());
  if (!parsed || typeof parsed.access_token !== "string") return null;
  return normaliseSession(parsed);
}

/**
 * Associated data for the session payload.
 *
 * The cookie's name already carries the deployment's backend (see `env.sessionCookieName`),
 * so binding to it means a session sealed by a portal talking to one Supabase project
 * cannot be presented to a portal talking to another — even if an operator reused the
 * secret between them, which they should not.
 */
export function sessionAad() {
  return `session|${config.cookieName}`;
}

/** @param {Request} req */
export function readSessionCookie(req) {
  const header = req.headers.get("cookie") ?? "";
  for (const part of header.split(";")) {
    const [name, ...rest] = part.trim().split("=");
    if (name === config.cookieName) return decodeSession(rest.join("="));
  }
  return null;
}

/**
 * The session cookie's attributes.
 *
 * `SameSite=Lax`, not `Strict`: a magic link or an OAuth redirect arrives as a top-level
 * navigation *from another site*, and a Strict cookie is not sent with it — so a parent
 * clicking the link in her inbox would land signed out, which is the bug this matrix
 * exists to avoid. Lax sends the cookie on exactly those top-level GET navigations and
 * withholds it from cross-site subrequests and cross-site POSTs, and the mutations that
 * matter are already refused by the central CSRF guard.
 *
 * `__Host-` (applied to the name by `env.authCookieName` on an https deployment) requires
 * `Secure`, `Path=/` and no `Domain`, which is what the rest of this object states.
 *
 * @param {object} session
 */
export function cookieAttributes(session) {
  return {
    httpOnly: true,
    sameSite: "Lax",
    path: "/",
    secure: config.secureCookies,
    maxAge: 60 * 60 * 12,
  };
}

/** @param {object} session */
export function sessionExpired(session) {
  const expiresAt = Number(session.expires_at ?? 0);
  // Refresh a minute early so a page render never races the expiry.
  return !expiresAt || expiresAt * 1000 < Date.now() + 60_000;
}

/**
 * Decodes the payload segment of a JWT without verifying its signature.
 *
 * Only used on tokens just received directly over HTTPS from GoTrue's own endpoints
 * (`/auth/v1/token` or `/auth/v1/passkeys/authentication/verify`) so callers can inspect
 * `amr` and `aal` claims; never used to trust an unauthenticated client-supplied token.
 *
 * @param {unknown} token
 * @returns {Record<string, any> | null}
 */
export function decodeJwtPayload(token) {
  if (typeof token !== "string") return null;
  const parts = token.split(".");
  if (parts.length !== 3 || !parts[1]) return null;
  try {
    const json = Buffer.from(parts[1], "base64url").toString("utf8");
    const parsed = JSON.parse(json);
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

/**
 * Exchanges a refresh token for a new session.
 *
 * Three outcomes, because two of them must not be confused. `refreshed` replaces the
 * cookie. `refused` is GoTrue answering "no" — the token is dead, sign this browser out.
 * `unreachable` is GoTrue not answering at all: a transport failure, a timeout, or a 5xx
 * says nothing about whether the session is still good, so it must never be treated as
 * a refusal. Conflating the two signed every parent out of her own portal whenever the
 * auth server hiccuped — and threw a 500 on the passkey page while doing it.
 *
 * @param {string} refreshToken
 * @returns {Promise<{status: "refreshed", session: object} | {status: "refused"} | {status: "unreachable"}>}
 */
export async function refreshSession(refreshToken) {
  /** @type {Response} */
  let res;
  try {
    res = await safeInternalFetch(`${config.supabaseUrl}/auth/v1/token?grant_type=refresh_token`, {
      method: "POST",
      headers: { apikey: config.anonKey, "Content-Type": "application/json" },
      body: JSON.stringify({ refresh_token: refreshToken }),
      timeoutMs: 8000,
    });
  } catch {
    return { status: "unreachable" };
  }
  // GoTrue answers 400/401/403 for a token it will not accept. Anything else that is
  // not a success — 429, 5xx, a proxy error page — is the server's problem, not the
  // parent's.
  if (res.status === 400 || res.status === 401 || res.status === 403) return { status: "refused" };
  if (!res.ok) return { status: "unreachable" };
  const json = await res.json().catch(() => null);
  // A 200 without a token is a broken server, not a verdict on the session.
  if (!json?.access_token) return { status: "unreachable" };
  const claims = decodeJwtPayload(json.access_token);
  return {
    status: "refreshed",
    session: {
      access_token: json.access_token,
      refresh_token: json.refresh_token,
      expires_at: json.expires_at ?? Math.floor(Date.now() / 1000) + 3600,
      email: json.user?.email ?? "",
      user_id: json.user?.id ?? "",
      ...(Array.isArray(claims?.amr) ? { amr: claims.amr } : {}),
      ...(typeof claims?.aal === "string" ? { aal: claims.aal } : {}),
    },
  };
}

/**
 * Development only. The portal's sign-in page offers magic links, Google, and
 * passkeys; this exists so local test runs do not need a mailbox, and is mounted
 * only when PORTAL_DEV_PASSWORD_LOGIN=1.
 * @param {string} email
 * @param {string} password
 */
export async function signInWithPasswordDev(email, password) {
  const client = createClient(config.supabaseUrl, config.anonKey, {
    auth: { persistSession: false, autoRefreshToken: false },
  });
  const { data, error } = await client.auth.signInWithPassword({ email, password });
  if (error) return { error: error.message, session: null };
  return { error: null, session: data?.session ?? null };
}

/**
 * Creates the server-side record for a freshly signed-in session.
 * @param {object} session
 * @param {string} [userAgent]
 */
export async function startPortalSession(session, userAgent = "") {
  const client = clientFor(session);
  const { data, error } = await client.rpc("rpc_portal_session_start_v1", {
    p_user_agent: sessionUserAgent(userAgent),
  });
  if (error || !data?.session_id) return { session, error: error?.message ?? "no session id" };
  return { session: { ...session, sid: data.session_id }, error: null };
}

/**
 * The check every request makes.
 *
 * @param {object} session
 * @returns {Promise<{ok: boolean, reason?: string, degraded?: boolean}>}
 */
export async function touchPortalSession(session) {
  if (!session?.sid) return { ok: false, reason: "unknown" };
  const client = clientFor(session);
  const { data, error } = await client.rpc("rpc_portal_session_touch_v1", {
    p_session: session.sid,
  });
  // Fail open: a transient failure must not lock a parent out of her own portal. The
  // cookie still expires on its own, and the next successful touch re-establishes the
  // truth.
  if (error) return { ok: true, degraded: true };
  return { ok: data?.ok === true, reason: String(data?.reason ?? "") };
}

/** Ends one server-side session. Returns whether the server confirmed revocation. */
export async function endPortalSession(session) {
  if (!session?.sid || !session?.access_token) return true;
  const client = clientFor(session);
  const { error } = await client.rpc("rpc_portal_session_end_v1", { p_session: session.sid });
  // Sign-out still drops the local cookie, but callers must distinguish a confirmed
  // revocation from a degraded local-only sign-out.
  if (error) {
    console.error("portal: session revoke failed:", error.message);
    return false;
  }
  return true;
}

/** A client bound to the caller's JWT. RLS does the authorization. */
/**
 * A client with no session.
 *
 * One page needs it: a finished deletion receipt, which is read by code because the
 * family it describes has no members left to sign in as. Everything else in the portal
 * runs as the caller.
 */
export function anonClient() {
  return createClient(config.supabaseUrl, config.anonKey, {
    global: { headers: requestIdHeaders() },
    auth: { persistSession: false, autoRefreshToken: false },
  });
}

export function clientFor(session) {
  return createClient(config.supabaseUrl, config.anonKey, {
    // Every backend call carries the request id, so append_audit() can join a
    // READ_SENSITIVE_DATA row to the portal line that caused it.
    global: { headers: requestIdHeaders({ Authorization: `Bearer ${session.access_token}` }) },
    auth: { persistSession: false, autoRefreshToken: false },
  });
}

/**
 * CSRF tokens live in `lib/csrf.js`: they are signed with this instance's key, they carry
 * their own issue time, and the decision is in one middleware rather than one branch per
 * route. Re-exported here because this module is the portal's session vocabulary and a
 * caller that mints a token should not have to know which file it moved to.
 */
export { newCsrfToken } from "./lib/csrf.js";

/** @param {Request} req @param {string} name */
export function readCookie(req, name) {
  const header = req.headers.get("cookie") ?? "";
  for (const part of header.split(";")) {
    const [key, ...rest] = part.trim().split("=");
    if (key === name) return rest.join("=");
  }
  return null;
}

/**
 * Where a signed-out parent was trying to go.
 *
 * Sign-in used to land everyone on `/`, so a parent who followed a bookmark to a device
 * page, or opened a link to a report, signed in and then had to find the page again. The
 * path is parked in this cookie for ten minutes, before the redirect to `/sign-in`, and
 * the first successful sign-in consumes it.
 */
export const RETURN_TO_COOKIE = "pd_return_to";

/**
 * A same-origin path that is safe to send a browser to after sign-in, or "" when the
 * value is not one.
 *
 * The value is a cookie, and a cookie is client-controlled, so this is the only place
 * that decides. It has to be a path — `/f/abc`, not a URL — because a redirect to
 * `//evil.com` or `https://evil.com` turns the portal's own sign-in into an open
 * redirect that a phishing link can point at its own copy of the sign-in page. It starts
 * with exactly one `/`, carries no backslashes (browsers read `\` as `/`, so `/\evil.com`
 * is `//evil.com`), no control characters (a header split is a response-splitting bug),
 * and it is checked both as it arrives and after percent-decoding, so `/%2F%2Fevil.com`
 * is refused too. Auth machinery is not a destination: returning to `/sign-in`,
 * `/auth/callback` or `/sign-out` would either loop or throw the sign-in away.
 *
 * @param {unknown} value
 * @returns {string} the path to navigate to, or "" when there is none
 */
export function safeReturnPath(value) {
  const raw = String(value ?? "");
  if (!raw || raw.length > 512) return "";
  if (!raw.startsWith("/") || raw.startsWith("//")) return "";
  if (raw.includes("\\")) return "";
  if (/[\u0000-\u001f\u007f]/.test(raw)) return "";
  if (notADestination(raw)) return "";

  /** @type {string} */
  let decoded = "";
  try {
    decoded = decodeURIComponent(raw);
  } catch {
    // A malformed escape is a reason to refuse, not to guess at what was meant.
    return "";
  }
  if (!decoded.startsWith("/") || decoded.startsWith("//")) return "";
  if (decoded.includes("\\")) return "";
  if (/[\u0000-\u001f\u007f]/.test(decoded)) return "";
  if (notADestination(decoded)) return "";
  return raw;
}

/**
 * True for the paths that are part of signing in rather than somewhere to go afterwards.
 * The boundary matters: `/sign-in-help` is a page someone could legitimately return to,
 * and it is only the root-level segments that are the machinery.
 *
 * @param {string} path
 */
function notADestination(path) {
  return /^\/(?:sign-in|sign-out|auth|assets|health)(?:[/?#]|$)/i.test(path);
}

export { enc };
