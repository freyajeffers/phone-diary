// @ts-check
// Session handling: cookie in, Supabase session out.
//
// Tokens live only in an HttpOnly cookie — never in localStorage, never in the
// page. The portal reads and writes through the caller's own JWT so RLS decides
// everything; it holds no service-role key at all.
//
// Known gap against §13.11: the spec calls for a server-side session record
// with reuse detection and revocation. This version keeps the tokens in the
// cookie and relies on GoTrue's refresh-token rotation, which is correct but
// does not yet give the portal its own "sign out everywhere" list.

import { createClient } from "@supabase/supabase-js";
import { config } from "./env.js";

const enc = new TextEncoder();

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
  };
}

export function encodeSession(session) {
  return Buffer.from(JSON.stringify(normaliseSession(session)), "utf8").toString("base64url");
}

/** @param {string} value */
export function decodeSession(value) {
  try {
    const json = Buffer.from(value, "base64url").toString("utf8");
    const parsed = JSON.parse(json);
    if (typeof parsed?.access_token !== "string") return null;
    // Normalised on read as well: cookies already issued in the old shape stay usable,
    // and the blank identity they carry is repaired rather than propagated.
    return normaliseSession(parsed);
  } catch {
    return null;
  }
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

/** @param {object} session */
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
 * Exchanges a refresh token for a new session.
 * @param {string} refreshToken
 */
export async function refreshSession(refreshToken) {
  const res = await fetch(`${config.supabaseUrl}/auth/v1/token?grant_type=refresh_token`, {
    method: "POST",
    headers: { apikey: config.anonKey, "Content-Type": "application/json" },
    body: JSON.stringify({ refresh_token: refreshToken }),
  });
  if (!res.ok) return null;
  const json = await res.json();
  if (!json.access_token) return null;
  return {
    access_token: json.access_token,
    refresh_token: json.refresh_token,
    expires_at: json.expires_at ?? Math.floor(Date.now() / 1000) + 3600,
    email: json.user?.email ?? "",
    user_id: json.user?.id ?? "",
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

/** A client bound to the caller's JWT. RLS does the authorization. */
export function clientFor(session) {
  return createClient(config.supabaseUrl, config.anonKey, {
    global: { headers: { Authorization: `Bearer ${session.access_token}` } },
    auth: { persistSession: false, autoRefreshToken: false },
  });
}

/** CSRF tokens: double-submit cookie, no server state. */
export function newCsrfToken() {
  const bytes = crypto.getRandomValues(new Uint8Array(24));
  return Buffer.from(bytes).toString("base64url");
}

/** @param {Request} req @param {string} name */
export function readCookie(req, name) {
  const header = req.headers.get("cookie") ?? "";
  for (const part of header.split(";")) {
    const [key, ...rest] = part.trim().split("=");
    if (key === name) return rest.join("=");
  }
  return null;
}

export { enc };
