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
import { validatePublicUrl } from "./lib/public-url.js";
import { requestIdHeaders } from "./lib/request-context.js";
import { tracedSupabaseFetch } from "./lib/tracing.js";

export { isLoopbackUrl };

/**
 * A client per call, with no storage: the portal is server-side, and a shared
 * client would leak one request's session into another's.
 */
export function authClient() {
  return createClient(config.supabaseUrl, config.anonKey, {
    global: { fetch: tracedSupabaseFetch, headers: requestIdHeaders() },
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
  if (forwardedHost) {
    const candidate = `${proto}://${forwardedHost}`;
    return validatePublicUrl(candidate, {
      allowedHosts: config.allowedHosts,
      allowedSchemes: ["http", "https"],
    })
      ? candidate
      : "";
  }

  // No proxy header: this request reached the portal directly, so its own scheme is
  // whatever the local connection was. `http` is right for a dev instance and the
  // deployed unit always arrives through a tunnel, which sets the headers above.
  const directProto = /^https?$/i.test(forwardedProto) ? forwardedProto.toLowerCase() : "http";
  const host = req.headers.get("host") || new URL(req.url).host;
  const candidate = `${directProto}://${host}`;
  return validatePublicUrl(candidate, {
    allowedHosts: config.allowedHosts,
    allowedSchemes: ["http", "https"],
  })
    ? candidate
    : "";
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

/**
 * The URL a browser is sent to for Google sign-in, with our own PKCE challenge on it.
 *
 * Built here rather than by `client.auth.signInWithOAuth` for one reason: the verifier must
 * stay in this process. The SDK keeps it in the browser's storage, which is the one place a
 * bearer-shaped secret must not live; `lib/oauth-flow.js` keeps it in a sealed HttpOnly
 * cookie instead and this function only ever sends the hash.
 *
 * @param {{redirectTo: string, codeChallenge: string}} options
 */
export function googleAuthorizeUrl({ redirectTo, codeChallenge }) {
  if (!redirectTo || !codeChallenge) {
    return { error: "the authorize URL needs a redirect target and a challenge", url: null };
  }
  const url = new URL(`${config.supabaseUrl}/auth/v1/authorize`);
  url.searchParams.set("provider", "google");
  url.searchParams.set("redirect_to", redirectTo);
  // S256 only. GoTrue accepts `plain`, and `plain` is no better than sending the verifier.
  url.searchParams.set("code_challenge", codeChallenge);
  url.searchParams.set("code_challenge_method", "s256");
  return { error: null, url: url.toString() };
}

/**
 * Exchanges an authorization code for a session, proving we hold the verifier.
 *
 * This is the request that makes the code useless to anyone else: GoTrue recomputes
 * `S256(verifier)` and refuses unless it matches the challenge the code was minted for.
 *
 * @param {string} code
 * @param {string} verifier
 */
export async function exchangePkceCode(code, verifier) {
  /** @type {Response} */
  let response;
  try {
    response = await tracedSupabaseFetch(`${config.supabaseUrl}/auth/v1/token?grant_type=pkce`, {
      method: "POST",
      headers: { apikey: config.anonKey, "Content-Type": "application/json" },
      body: JSON.stringify({ auth_code: code, code_verifier: verifier }),
      signal: AbortSignal.timeout(10_000),
    });
  } catch {
    // A transport failure is not a verdict on the code; the caller says "try again".
    return { error: "auth_unreachable", session: null };
  }
  if (!response.ok) {
    const detail = await response.text().catch(() => "");
    // The provider's sentence is for the log. `portal/src/lib/magic-link.js` maps the
    // failure codes onto sentences the sign-in page owns.
    return { error: `pkce_exchange_failed ${response.status} ${detail.slice(0, 200)}`, session: null };
  }
  const json = await response.json().catch(() => null);
  if (!json?.access_token) return { error: "pkce_exchange_empty", session: null };
  return {
    error: null,
    session: {
      access_token: json.access_token,
      refresh_token: json.refresh_token,
      expires_at: json.expires_at ?? Math.floor(Date.now() / 1000) + Number(json.expires_in ?? 3600),
      email: json.user?.email ?? "",
      user_id: json.user?.id ?? "",
    },
  };
}

/**
 * Exchanges an authorization code for a session using the SDK's stored verifier.
 *
 * No longer used by the portal: `exchangePkceCode` above keeps the verifier in a sealed
 * cookie instead of the browser's storage, which is the whole point of `R9-PT-02`. Kept
 * exported for the CLI tooling that signs in non-interactively with a `flowType: 'pkce'`
 * client of its own.
 */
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
