import { timingSafeEqual } from "node:crypto";

/**
 * Defense-in-depth HTTP headers (§13.10, §13.11).
 *
 * HSTS is emitted only when the portal is configured for secure cookies: a
 * localhost HTTP instance must never ask a browser to pin it to HTTPS.
 *
 * @param {{secureCookies: boolean, supabaseUrl?: string}} config
 * @returns {Record<string, string>}
 */
export function securityHeaders(config) {
  let supabaseOrigin = "";
  if (config.supabaseUrl) {
    try {
      supabaseOrigin = new URL(config.supabaseUrl).origin;
    } catch {
      // Keep the CSP same-origin-only when configuration is malformed.
    }
  }
  const connectSources = supabaseOrigin
    ? `connect-src 'self' ${supabaseOrigin}; `
    : "connect-src 'self'; ";
  const headers = {
    "Content-Security-Policy":
      "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; " +
      connectSources +
      "frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "same-origin",
    "X-Frame-Options": "DENY",
    // Google OAuth uses a popup/redirect; same-origin-allow-popups isolates the
    // browsing context without breaking it.
    "Cross-Origin-Opener-Policy": "same-origin-allow-popups",
    "Permissions-Policy":
      "camera=(), microphone=(), geolocation=(), payment=(), usb=()",
  };
  if (config.secureCookies) {
    headers["Strict-Transport-Security"] = "max-age=31536000; includeSubDomains";
  }
  return headers;
}

/**
 * Only a real loopback TCP peer may read /health/detail or /metrics.
 *
 * A Cloudflare tunnel connects from loopback too, but its requests carry
 * CF-Connecting-IP. Treating those as loopback would publish the deployment
 * commit and database hostname to every internet scanner.
 *
 * Any forwarding header is refused, not just Cloudflare's: a reverse proxy in
 * front of the portal — Caddy, nginx, a load balancer — adds `X-Forwarded-For`
 * or `Forwarded` and forgets `CF-Connecting-IP`, and the peer address it leaves
 * behind is loopback. The header is the evidence that the connection was
 * proxied, whatever the proxy chose to call itself, so a request carrying one
 * never counts as local even from 127.0.0.1.
 *
 * `X-Forwarded-Host` and `X-Forwarded-Proto` are on the list for the same
 * reason and matter even when the others have been stripped: they are the two
 * headers a deployment's own links are built from, so a request that carries
 * one came through something that rewrites this portal's idea of its own
 * address — the last request that should be given a commit hash.
 *
 * @param {{remoteIp?: string|null, cfConnectingIp?: string|null, xForwardedFor?: string|null,
 *   xRealIp?: string|null, forwarded?: string|null, xForwardedHost?: string|null,
 *   xForwardedProto?: string|null, authorization?: string|null, token?: string}} req
 * @returns {boolean}
 */
export function healthDetailAllowed(req) {
  const forwarding = [
    req.cfConnectingIp,
    req.xForwardedFor,
    req.xRealIp,
    req.forwarded,
    req.xForwardedHost,
    req.xForwardedProto,
  ];
  if (forwarding.some((value) => value !== null && value !== undefined && String(value) !== "")) {
    return false;
  }
  const ip = (req.remoteIp ?? "").trim();
  if (ip === "127.0.0.1" || ip === "::1" || ip === "::ffff:127.0.0.1") return true;

  const supplied = (req.authorization ?? "").replace(/^Bearer\s+/i, "");
  const expected = req.token ?? "";
  if (!expected || !supplied) return false;
  const a = Buffer.from(supplied);
  const b = Buffer.from(expected);
  return a.length === b.length && timingSafeEqual(a, b);
}

/** Public health never carries build or deployment metadata. */
export function publicHealth(ok) {
  return { status: ok ? "ok" : "degraded" };
}
