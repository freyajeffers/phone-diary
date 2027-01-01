// Shared CORS policy for the two Edge Functions.
//
// Browser calls are limited to the portal origin. Server-to-server calls do not
// carry an Origin header and continue without a CORS response header. The
// allow-list can be replaced at deploy time with PORTAL_ALLOWED_ORIGINS, a
// comma-separated list of HTTP(S) origins.
//
// Loopback is deliberately not a default (R12-CR-10). A browser page served from
// localhost could otherwise call a deployed function with a user's cookie, and
// the default list ships to production. A developer who wants their local portal
// to call the hosted function sets PORTAL_ALLOWED_ORIGINS explicitly; the portal
// itself is server-to-server and sends no Origin at all.

export const DEFAULT_ALLOWED_ORIGINS = Object.freeze([
  "https://portal.freyajeffers.rocks",
]);

const ALLOWED_HEADERS = "authorization, content-type, apikey, x-client-info";
const ALLOWED_METHODS = "POST, OPTIONS";

/** @param {string} value */
function normalizeOrigin(value) {
  const candidate = value.trim();
  let parsed;
  try {
    parsed = new URL(candidate);
  } catch {
    throw new Error(`invalid CORS origin: ${value}`);
  }

  if (
    !["http:", "https:"].includes(parsed.protocol) ||
    parsed.pathname !== "/" ||
    parsed.search ||
    parsed.hash ||
    parsed.username ||
    parsed.password
  ) {
    throw new Error(`invalid CORS origin: ${value}`);
  }
  return parsed.origin;
}

/**
 * @param {string | undefined} raw
 * @returns {Set<string>}
 */
export function parseAllowedOrigins(raw) {
  const values = raw === undefined ? DEFAULT_ALLOWED_ORIGINS : raw.split(",");
  const origins = new Set();
  for (const value of values) {
    if (!value.trim()) continue;
    origins.add(normalizeOrigin(value));
  }
  return origins;
}

function configuredOrigins() {
  // `globalThis.Deno` keeps the module runnable under Node for the local unit
  // tests while allowing the Edge Runtime to read its deployment environment.
  const deno = /** @type {{ env?: { get(name: string): string | undefined } } | undefined} */ (
    globalThis.Deno
  );
  return parseAllowedOrigins(deno?.env?.get("PORTAL_ALLOWED_ORIGINS"));
}

/** @param {Request} request @param {Set<string>} [origins] */
export function corsHeaders(request, origins = configuredOrigins()) {
  const headers = new Headers({
    "Access-Control-Allow-Headers": ALLOWED_HEADERS,
    "Access-Control-Allow-Methods": ALLOWED_METHODS,
    "Access-Control-Max-Age": "600",
    Vary: "Origin",
  });
  const origin = request.headers.get("Origin");
  if (origin && origins.has(origin)) {
    headers.set("Access-Control-Allow-Origin", origin);
  }
  return headers;
}

/** @param {Request} request @param {unknown} body @param {number} [status] @param {Set<string>} [origins] */
export function jsonResponse(request, body, status = 200, origins = configuredOrigins()) {
  const headers = corsHeaders(request, origins);
  headers.set("Content-Type", "application/json");
  return new Response(JSON.stringify(body), { status, headers });
}

/**
 * Handles CORS rejection and preflight. Returns a response when the function
 * should stop, or null for a normal request that the caller should handle.
 *
 * @param {Request} request
 * @param {Set<string>} [origins]
 * @returns {Response | null}
 */
export function handleCors(request, origins = configuredOrigins()) {
  const origin = request.headers.get("Origin");
  if (origin && !origins.has(origin)) {
    return jsonResponse(request, { error: "origin_not_allowed" }, 403, origins);
  }

  if (request.method !== "OPTIONS") return null;

  const requestedMethod = request.headers.get("Access-Control-Request-Method");
  if (requestedMethod && requestedMethod !== "POST") {
    return jsonResponse(request, { error: "method_not_allowed" }, 405, origins);
  }

  return new Response(null, { status: 204, headers: corsHeaders(request, origins) });
}
