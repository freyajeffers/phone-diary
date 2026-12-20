// @ts-check
// Canonical validation for every portal URL that is public-facing.
//
// Hosts are exact entries, never patterns. URL parsing happens before comparison so userinfo,
// casing, trailing dots, and Unicode cannot turn an apparent host into a different authority.

/** @param {unknown} value */
function text(value) {
  return typeof value === "string" ? value.trim() : "";
}

/**
 * Return the URL-normalized authority used by the allowlist, or null for malformed input.
 * @param {unknown} value host[:port] (not a URL)
 * @returns {string|null}
 */
function canonicalHost(value) {
  const raw = text(value);
  if (!raw || raw.includes("*") || raw.includes("/") || raw.includes("@")) return null;
  try {
    const url = new URL(`https://${raw}`);
    if (url.username || url.password || url.pathname !== "/" || url.search || url.hash) return null;
    // URL.hostname is lower-cased and IDN-normalized to ASCII by the platform URL parser.
    if (!url.hostname || url.port === "") return url.hostname;
    return `${url.hostname}:${url.port}`;
  } catch {
    return null;
  }
}

/**
 * Parse PORTAL_ALLOWED_HOSTS. Any malformed entry invalidates the whole configuration rather
 * than silently shrinking the operator's intended pin set.
 * @param {unknown} value comma-separated host[:port] entries
 * @returns {Set<string>}
 */
export function parseAllowedHosts(value) {
  const raw = text(value);
  if (!raw) return new Set();
  const entries = raw.split(",").map((entry) => canonicalHost(entry));
  if (entries.some((entry) => !entry)) return new Set();
  return new Set(/** @type {string[]} */ (entries));
}

/**
 * Exact-match host check. An absent or empty allowlist always rejects.
 * @param {unknown} host
 * @param {Set<string>|string[]|undefined} [allowedHosts]
 */
export function isAllowedHost(host, allowedHosts = new Set()) {
  const canonical = canonicalHost(host);
  if (!canonical || !allowedHosts || (allowedHosts instanceof Set ? allowedHosts.size : allowedHosts.length) === 0) return false;
  return allowedHosts instanceof Set ? allowedHosts.has(canonical) : allowedHosts.includes(canonical);
}

/**
 * Validate a public URL against an exact host allowlist and permitted schemes/ports.
 * @param {unknown} value
 * @param {{allowedHosts?: Set<string>|string[], allowedSchemes?: string[], allowedPorts?: Set<string>|string[]}} [options]
 */
export function validatePublicUrl(value, options = {}) {
  const raw = text(value);
  if (!raw || raw.includes("\\") || !options.allowedHosts || options.allowedHosts.size === 0) return false;
  let url;
  try {
    url = new URL(raw);
  } catch {
    return false;
  }
  if (!url.hostname || url.username || url.password || url.hash) return false;
  const schemes = options.allowedSchemes ?? ["https"];
  if (!schemes.includes(url.protocol.slice(0, -1).toLowerCase())) return false;
  const port = url.port || (url.protocol === "https:" ? "443" : url.protocol === "http:" ? "80" : "");
  if (options.allowedPorts) {
    const ports = options.allowedPorts;
    if (!(ports instanceof Set ? ports.has(port) : ports.includes(port))) return false;
  }
  return isAllowedHost(url.host, options.allowedHosts);
}
