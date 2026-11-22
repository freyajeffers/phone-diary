// @ts-check
// Sign-in methods: magic link, Google, and passkeys. No passwords.
//
// Why no password: a password is the thing people reuse, phish, and forget, and it
// is the only credential in this system that the server can be tricked into
// checking against a stolen list. Every method here is either possession-based
// (the mailbox, the authenticator) or delegated to a provider that does it better.
//
// All three produce a Supabase session. The portal stores those tokens in an
// HttpOnly cookie and never holds a service-role key: RLS still decides everything.

import { createClient } from "@supabase/supabase-js";
import { config } from "./env.js";

/**
 * A client per call, with no storage: the portal is server-side, and a shared
 * client would leak one request's session into another's.
 */
export function authClient() {
  return createClient(config.supabaseUrl, config.anonKey, {
    auth: {
      persistSession: false,
      autoRefreshToken: false,
      detectSessionInUrl: false,
    },
  });
}

/**
 * @param {any} req
 * Where auth callbacks should land. Behind a tunnel the request origin is the
 * proxy's, so an explicit public URL wins when it is configured.
 */
export function publicBaseUrl(req) {
  if (config.publicUrl) return config.publicUrl;
  const proto = req.headers.get("x-forwarded-proto") ?? "http";
  const host = req.headers.get("x-forwarded-host") ?? req.headers.get("host");
  return `${proto}://${host}`;
}

/** @param {string} email @param {string} redirectTo */
export async function startMagicLink(email, redirectTo) {
  const client = authClient();
  const { error } = await client.auth.signInWithOtp({
    email,
    options: {
      emailRedirectTo: redirectTo,
      // A parent invited by another parent should be able to sign in without a
      // separate invitation step; access is still gated by family membership.
      shouldCreateUser: true,
    },
  });
  return { error: error?.message ?? null };
}

/** @param {string} redirectTo */
export async function googleAuthorizeUrl(redirectTo) {
  const client = authClient();
  const { data, error } = await client.auth.signInWithOAuth({
    provider: "google",
    options: { redirectTo, skipBrowserRedirect: true },
  });
  if (error) return { error: error.message, url: null };
  return { error: null, url: data?.url ?? null };
}

/** @param {string} code */
export async function exchangeCode(code) {
  const client = authClient();
  const { data, error } = await client.auth.exchangeCodeForSession(code);
  if (error) return { error: error.message, session: null };
  return { error: null, session: data?.session ?? null };
}

/**
 * Magic links arrive as a token hash rather than a code, because the email is
 * opened in a different browser from the one that requested it.
 */
/** @param {string} tokenHash @param {string} type */
export async function verifyTokenHash(tokenHash, type) {
  const client = authClient();
  const { data, error } = await client.auth.verifyOtp({
    token_hash: tokenHash,
    type: /** @type {any} */ (type || "magiclink"),
  });
  if (error) return { error: error.message, session: null };
  return { error: null, session: data?.session ?? null };
}

/**
 * Passkey sign-in happens in the browser, because WebAuthn is a browser API. The
 * page posts the resulting tokens here, and this verifies them before trusting
 * anything in them: an endpoint that accepted tokens verbatim would let any script
 * set a session cookie.
 */
/** @param {string} accessToken */
export async function userFromAccessToken(accessToken) {
  const client = authClient();
  const { data, error } = await client.auth.getUser(accessToken);
  if (error || !data?.user) return { error: error?.message ?? "invalid token", user: null };
  return { error: null, user: data.user };
}

/** What the page needs to run WebAuthn itself. These are public values. */
export const passkeyConfig = {
  supabaseUrl: config.supabaseUrl,
  anonKey: config.anonKey,
};
