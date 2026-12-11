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
import { config, isLoopbackUrl } from "./env.js";
import { requestIdHeaders } from "./lib/request-context.js";

export { isLoopbackUrl };

/**
 * A client per call, with no storage: the portal is server-side, and a shared
 * client would leak one request's session into another's.
 */
export function authClient() {
  return createClient(config.supabaseUrl, config.anonKey, {
    global: { headers: requestIdHeaders() },
    auth: {
      persistSession: false,
      autoRefreshToken: false,
      detectSessionInUrl: false,
    },
  });
}

/**
 * The first value of a header a proxy may have appended to.
 *
 * Tunnel → reverse proxy → portal means `X-Forwarded-Host` can arrive as
 * `portal.example.com, internal:8090`, and `X-Forwarded-Proto` as `https, http`. The
 * value that describes the request the parent made is the one the *client-facing* proxy
 * wrote, which is the first. Using the whole header built
 * `https://portal.example.com, internal:8090/auth/callback` and every magic link it
 * emailed was an address no browser could open.
 *
 * @param {string|null|undefined} value
 */
function firstForwarded(value) {
  return String(value ?? "").split(",")[0].trim();
}

/**
 * A host[:port] a URL can be built from, or "" when the value is not one.
 *
 * The forwarded host is only believed because the origin is bound to loopback, but it is
 * still a request header: a value carrying a `/`, `@`, or space would turn the magic
 * link's redirect into a different URL than the one this function appears to return.
 * Letters, digits, dots, colons and the brackets of an IPv6 literal are the whole of a
 * host; anything else is refused and the request's own `Host` is used instead.
 *
 * @param {string} value
 */
function safeHost(value) {
  return /^[A-Za-z0-9.\-:[\]]+$/.test(value) ? value : "";
}

/**
 * @param {any} req
 * Where auth callbacks should land. Behind a tunnel the request origin is the
 * proxy's, so an explicit public URL wins when it is configured.
 *
 * Two rules, in order, and the order is the security property:
 *
 *   1. A public URL that names a public host is *the* origin. It is mandatory there
 *      (env.assertConfigured), so no header can move a magic link, an OAuth redirect or
 *      an invite link to a hostname the caller chose. This is the case a spoofed `Host`
 *      or `X-Forwarded-Host` used to be able to change.
 *   2. A development instance (loopback public URL, or none configured) follows the
 *      proxy's headers, because that is how a tunnel in front of it produces links a
 *      browser can follow. It is safe because the process binds loopback: nothing but
 *      this machine can reach it, and the host allowlist still gates what the tunnel
 *      may forward (routes/middleware.js `hostGuard`).
 */
export function publicBaseUrl(req) {
  if (config.publicUrl && (config.publiclyServed || !isLoopbackUrl(config.publicUrl))) {
    return config.publicUrl;
  }

  const forwardedHost = safeHost(firstForwarded(req.headers?.get("x-forwarded-host")));
  const forwardedProto = firstForwarded(req.headers?.get("x-forwarded-proto"));
  // Only the two protocols a browser can follow, and only the first one named. A proxy
  // chain that writes `https, http` is describing the same request twice; a value that
  // is neither is not a scheme at all.
  const proto = /^https?$/i.test(forwardedProto) ? forwardedProto.toLowerCase() : "https";

  // A loopback PORTAL_PUBLIC_URL is right for a dev instance and wrong for a request that
  // arrived through a tunnel: the deployed unit carried `http://127.0.0.1:8090`, so every
  // magic link it emailed pointed at the parent's own machine and nobody could sign in on
  // the public host. Trust the proxy's own headers in that case rather than the setting.
  if (config.publicUrl && !(isLoopbackUrl(config.publicUrl) && forwardedHost)) {
    return config.publicUrl;
  }
  if (forwardedHost) return `${proto}://${forwardedHost}`;

  // No proxy header: this request reached the portal directly, so its own scheme is
  // whatever the local connection was. `http` is right for a dev instance and the
  // deployed unit always arrives through a tunnel, which sets the headers above.
  const directProto = /^https?$/i.test(forwardedProto) ? forwardedProto.toLowerCase() : "http";
  const host = req.headers.get("host");
  return `${directProto}://${host}`;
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
  // Carry the code as well as the message: GoTrue puts the discriminating value in
  // `code` (over_email_send_rate_limit) and a generic sentence in `message`.
  return { error: error ? `${error.message ?? ""} ${error.code ?? ""}`.trim() : null };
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
