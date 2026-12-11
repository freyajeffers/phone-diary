// @ts-check
/**
 * Sealed cookie payloads: AES-256-GCM, one key per purpose, the cookie's own name as
 * associated data.
 *
 * The portal used to keep its session in a base64url blob of plain JSON. Everything in it
 * — the Supabase access token, the refresh token, the account id, the `portal_sessions` row
 * id — was readable to anyone who could read the cookie, and *editable* by anyone who could
 * write one: stripping `sid` was enough to make the portal mint a fresh, unrevokable
 * session row, and swapping `user_id`/`email` decoupled the cookie's identity from the
 * token's. Base64 is an encoding, and an encoding is not a boundary.
 *
 * What this module provides instead:
 *
 *   - **Confidentiality.** The tokens are unreadable without the key. A stolen cookie is
 *     still a stolen session — no encryption changes that — but a cookie that leaks into a
 *     log, a screenshot, a support bundle, or a shared laptop's history is a random string
 *     rather than a bearer token for someone's family diary.
 *   - **Integrity.** GCM's tag covers the ciphertext, so a single flipped bit anywhere
 *     fails to open. There is no partially-valid payload to reason about: `openPayload`
 *     answers `null` and the caller signs the browser out.
 *   - **Binding to a place.** `aad` names the cookie this payload belongs in. A session
 *     exported from one cookie name cannot be replayed into another, and a ciphertext
 *     moved between purposes (a step-up ticket stuffed into the session cookie, say) fails
 *     to authenticate even though the key derivation is the same shape.
 *
 * Rotation is a version prefix rather than a second code path: a payload that does not
 * begin with the current version is not this format, and is refused the same way a
 * tampered one is.
 */

import { createCipheriv, createDecipheriv, randomBytes } from "node:crypto";

/** Bumped when the payload shape changes; old cookies are then refused, not misread. */
export const SEAL_VERSION = "pd1";

const IV_BYTES = 12;
const TAG_BYTES = 16;
const KEY_BYTES = 32;

/**
 * Encrypts a value for one cookie.
 *
 * @param {unknown} value JSON-serialisable payload
 * @param {Buffer} key 32 bytes
 * @param {string} aad associated data — the purpose and cookie name
 * @returns {string} `pd1.<iv>.<ciphertext>.<tag>`, all base64url
 */
export function sealPayload(value, key, aad) {
  assertKey(key);
  const iv = randomBytes(IV_BYTES);
  const cipher = createCipheriv("aes-256-gcm", key, iv);
  cipher.setAAD(Buffer.from(String(aad), "utf8"));
  const body = Buffer.concat([
    cipher.update(Buffer.from(JSON.stringify(value), "utf8")),
    cipher.final(),
  ]);
  return [
    SEAL_VERSION,
    iv.toString("base64url"),
    body.toString("base64url"),
    cipher.getAuthTag().toString("base64url"),
  ].join(".");
}

/**
 * Opens a sealed payload, or answers null.
 *
 * Null is the only failure: a wrong key, a wrong `aad`, a tampered byte, a truncated
 * value, a payload from the previous format and a payload from a future version are all
 * "this is not a cookie I issued". Collapsing them is deliberate — a caller that could
 * tell them apart would be tempted to report the difference to the visitor, and the
 * difference is only ever interesting to someone probing.
 *
 * @param {string} text
 * @param {Buffer} key
 * @param {string} aad
 * @returns {any|null}
 */
export function openPayload(text, key, aad) {
  if (!isKey(key)) return null;
  const parts = String(text ?? "").split(".");
  if (parts.length !== 4 || parts[0] !== SEAL_VERSION) return null;

  const iv = decode(parts[1]);
  const body = decode(parts[2]);
  const tag = decode(parts[3]);
  if (!iv || !body || !tag) return null;
  if (iv.length !== IV_BYTES || tag.length !== TAG_BYTES || body.length === 0) return null;

  try {
    const decipher = createDecipheriv("aes-256-gcm", key, iv);
    decipher.setAAD(Buffer.from(String(aad), "utf8"));
    decipher.setAuthTag(tag);
    const plain = Buffer.concat([decipher.update(body), decipher.final()]).toString("utf8");
    const parsed = JSON.parse(plain);
    // A payload that authenticated but is not an object is not one of ours; GCM proved
    // the bytes came from this key, not that they have the shape the caller needs.
    return parsed && typeof parsed === "object" ? parsed : null;
  } catch {
    return null;
  }
}

/**
 * base64url is permissive: it ignores unknown characters and tolerates bad padding, so a
 * corrupted segment can decode to something shorter rather than throwing. Length checks
 * downstream are what actually decide, but a segment that cannot be decoded at all is
 * cheaper to reject here.
 *
 * @param {string} value
 * @returns {Buffer|null}
 */
function decode(value) {
  if (typeof value !== "string" || value.length === 0) return null;
  if (!/^[A-Za-z0-9_-]+$/.test(value)) return null;
  try {
    return Buffer.from(value, "base64url");
  } catch {
    return null;
  }
}

/** @param {unknown} key */
export function isKey(key) {
  return Buffer.isBuffer(key) && key.length === KEY_BYTES;
}

/** @param {unknown} key */
function assertKey(key) {
  if (!isKey(key)) throw new Error("session-seal: key must be 32 bytes");
}

/**
 * True when a value looks like a sealed payload this module wrote. Used by tests and by
 * the guards that assert no cookie carries plaintext JSON any more.
 *
 * @param {unknown} value
 */
export function looksSealed(value) {
  const parts = String(value ?? "").split(".");
  return parts.length === 4 && parts[0] === SEAL_VERSION;
}
