/**
 * What a control hands to the request that follows it.
 *
 * The portal's one-time secrets — a phone's restore code, an invite link — are issued by
 * a POST and read by the GET that follows. They used to travel in the URL, which puts a
 * live credential in the Location header, in the browser's address bar, and in the
 * history of a shared device (a restore code is enough to take a phone's diary back).
 * They now travel in a short-lived `HttpOnly` cookie the reading page expires as it
 * reads, and this module is the only place that shape is written down.
 *
 * Everything here is pure: a value in, a value out, no request, no clock. `index.js`
 * starts a server at import time and cannot be imported by a test, so the payloads a
 * route depends on have to live somewhere a test can reach.
 */

/** The restore code issued for one device, read once by that device's page. */
export const RESTORE_CODE_COOKIE = "pd_restore_code";

/** The invite token a parent just created, read once by the family overview. */
export const INVITE_CREATED_COOKIE = "pd_invite_created";

/**
 * Two minutes: long enough for a 303 round trip and one page render, short enough that a
 * secret is not sitting in the cookie jar while the parent reads the page aloud.
 */
export const CONTROL_COOKIE_TTL_SECONDS = 120;

/**
 * The alphabet a restore code is drawn from (`rpc_create_restore_code_v1`: no 0/O/1/I).
 * Ten characters today; the range allows the backend to widen it without this rejecting
 * a code the backend itself just issued.
 */
const RESTORE_CODE_SHAPE = /^[A-Za-z0-9]{6,32}$/;

/** Invite tokens are 32 random bytes, base64url, ~43 characters, and at least 16. */
const INVITE_TOKEN_SHAPE = /^[A-Za-z0-9_-]{16,128}$/;

/**
 * One path segment, from a route param, on its way into a cookie Path attribute.
 * Deliberately narrow: `/`, `.`, `%` and `;` in a cookie path are how a secret ends up
 * somewhere other than the page that asked for it.
 */
const PATH_SEGMENT_SHAPE = /^[A-Za-z0-9-]{1,64}$/;

/** @param {unknown} value @returns {value is string} */
function isTimestamp(value) {
  return typeof value === "string" && value.length > 0 && value.length <= 40 && Number.isFinite(Date.parse(value));
}

/**
 * A restore code cookie path: the one device's page, and nothing else.
 *
 * @param {string} familyId
 * @param {string} deviceId
 * @returns {string} `/f/<family>/devices/<device>`, or `""` when either id is not a
 *   plain path segment — the caller should then not set the cookie at all rather than
 *   fall back to `/`.
 */
export function restoreCodePath(familyId, deviceId) {
  const family = String(familyId ?? "");
  const device = String(deviceId ?? "");
  if (!PATH_SEGMENT_SHAPE.test(family) || !PATH_SEGMENT_SHAPE.test(device)) return "";
  return `/f/${family}/devices/${device}`;
}

/**
 * An invite cookie path: the family overview that renders the link.
 *
 * @param {string} familyId
 * @returns {string}
 */
export function inviteCreatedPath(familyId) {
  const family = String(familyId ?? "");
  return PATH_SEGMENT_SHAPE.test(family) ? `/f/${family}` : "";
}

/**
 * The payload is JSON rather than `code|expiry`: a code is drawn from a fixed alphabet
 * today, but a separator that can also appear in a value is a bug waiting for the first
 * change to the alphabet. Hono's cookie helpers encode and decode exactly once, so the
 * value is written as-is.
 *
 * @param {{code: string, expiresAt: string}} issued
 * @returns {string}
 */
export function encodeRestoreCode({ code, expiresAt }) {
  return JSON.stringify({ code: String(code ?? ""), expiresAt: String(expiresAt ?? "") });
}

/**
 * Reads a restore-code cookie back, and refuses anything that is not exactly the shape
 * this portal writes. A tampered or truncated cookie renders nothing rather than
 * half a code.
 *
 * @param {string | undefined | null} raw
 * @returns {{code: string, expiresAt: string} | null}
 */
export function decodeRestoreCode(raw) {
  const value = parseJsonObject(raw);
  if (!value) return null;
  const code = typeof value.code === "string" ? value.code.trim() : "";
  if (!RESTORE_CODE_SHAPE.test(code)) return null;
  if (!isTimestamp(value.expiresAt)) return null;
  return { code, expiresAt: value.expiresAt };
}

/**
 * @param {{token: string, expiresAt: string}} issued
 * @returns {string}
 */
export function encodeInviteCreated({ token, expiresAt }) {
  return JSON.stringify({ token: String(token ?? ""), expiresAt: String(expiresAt ?? "") });
}

/**
 * @param {string | undefined | null} raw
 * @returns {{token: string, expiresAt: string} | null}
 */
export function decodeInviteCreated(raw) {
  const value = parseJsonObject(raw);
  if (!value) return null;
  const token = typeof value.token === "string" ? value.token.trim() : "";
  if (!INVITE_TOKEN_SHAPE.test(token)) return null;
  if (!isTimestamp(value.expiresAt)) return null;
  return { token, expiresAt: value.expiresAt };
}

/**
 * The token a parent pasted: the whole link, a link with a query string, or the code on
 * its own. The join form has always accepted all three, and a token that does not look
 * like one is refused here rather than sent to the backend to fail obscurely.
 *
 * @param {string | undefined | null} raw
 * @returns {string} the token, or `""` when the text does not carry one
 */
export function inviteToken(raw) {
  const text = String(raw ?? "").trim();
  if (text === "") return "";
  // Drop a query string or fragment first: the last path segment of
  // `https://host/join/<token>?from=mail#top` is not `<token>?from=mail`.
  const path = text.split(/[?#]/, 1)[0];
  const candidate = path.includes("/") ? (path.split("/").filter(Boolean).pop() ?? "") : path;
  return INVITE_TOKEN_SHAPE.test(candidate) ? candidate : "";
}

/**
 * The link a parent sends. Built from the public base and the token, never stored: a URL
 * kept in a cookie would go stale the moment the portal moves.
 *
 * @param {string} baseUrl
 * @param {string} token
 * @returns {string}
 */
export function inviteLink(baseUrl, token) {
  const base = String(baseUrl ?? "").replace(/\/+$/, "");
  const value = String(token ?? "");
  return INVITE_TOKEN_SHAPE.test(value) ? `${base}/join/${value}` : "";
}

/**
 * @param {string | undefined | null} raw
 * @returns {Record<string, unknown> | null}
 */
function parseJsonObject(raw) {
  if (typeof raw !== "string" || raw.length === 0 || raw.length > 512) return null;
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return null;
  }
  if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) return null;
  return parsed;
}
