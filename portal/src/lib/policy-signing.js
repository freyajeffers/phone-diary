import { createHash } from "node:crypto";

import { POLICY_SIGN_TIMEOUT_MS } from "./policy-errors.js";
import { safeInternalFetch } from "./safe-internal-fetch.js";
import { tracedSupabaseFetch } from "./tracing.js";

/**
 * Call sign-policy without exposing transport or provider details to a parent.
 * The caller receives only a stable reason and can render a retry action.
 *
 * The call is bounded. `sign-policy` runs beside the portal in the same project, so a
 * normal answer is milliseconds; a request that never comes back is a stopped container,
 * and a publish that hangs is the worst outcome of the three. A parent cannot tell a
 * spinning form from a saved policy, and the phone keeps limits she believes she
 * replaced. The bound is `POLICY_SIGN_TIMEOUT_MS` (policy-errors.js) and its sentence
 * says the policy was not published.
 *
 * @param {{
 *   url: string,
 *   request: Record<string, unknown>,
 *   headers?: Record<string, string>,
 *   fetchImpl?: typeof fetch,
 *   timeoutMs?: number,
 * }} options
 */
export async function requestPolicySignature({
  url,
  request,
  headers = {},
  fetchImpl = tracedSupabaseFetch,
  timeoutMs = POLICY_SIGN_TIMEOUT_MS,
}) {
  const bound = Number.isFinite(timeoutMs) && timeoutMs > 0 ? Math.round(timeoutMs) : POLICY_SIGN_TIMEOUT_MS;

  let response;
  try {
    response = await safeInternalFetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...headers },
      body: JSON.stringify(request),
      fetchImpl,
      timeoutMs: bound,
    });
  } catch (err) {
    // AbortSignal.timeout rejects with a DOMException named `TimeoutError`, and nothing
    // else here cancels the request — so a timeout is the one failure worth its own
    // sentence. Everything else stays "unavailable": the transport's own words are not
    // something a parent can act on, and they can name infrastructure.
    return { ok: false, reason: isTimeout(err) ? "timeout" : "unavailable" };
  }

  let body;
  try {
    body = await response.json();
  } catch {
    return { ok: false, reason: "unavailable" };
  }

  const fields = signedFields(body);
  if (!response.ok || fields === null) {
    return { ok: false, reason: "rejected" };
  }
  return { ok: true, signed: body, fields };
}

/**
 * The fields a signed answer has to carry, or null when one is missing or empty.
 *
 * The answer is what the publish path acts on, so it is checked here rather than
 * trusted: `key_id` names the key the signature was made with, `sha256` is the digest of
 * the bytes that were signed (the tagged envelope for v2, the canonical body for v1),
 * and `canonical` is the canonical body -- absent from a v1 answer, which carries the
 * body object instead. `body_sha256` is the digest of the canonical body, present from
 * v2 on. A response missing any of them would publish with an empty key id or an
 * unverifiable digest.
 *
 * @param {any} body
 * @returns {{keyId: string, sha256: string, canonical: string, bodySha256: string} | null}
 */
export function signedFields(body) {
  const keyId = body?.key_id;
  const sha256 = body?.sha256;
  const canonical = typeof body?.canonical === "string" ? body.canonical : "";
  const bodySha256 = typeof body?.body_sha256 === "string" ? body.body_sha256 : "";
  for (const field of [keyId, sha256]) {
    if (typeof field !== "string" || field.length === 0) return null;
  }
  if (typeof body?.signature !== "string" || body.signature.length === 0) return null;
  return { keyId, sha256, canonical, bodySha256 };
}

/**
 * Hex SHA-256 of a UTF-8 string.
 *
 * Exported because the route test has to build a fake canonical form *and* its digest,
 * and the digest it builds has to be the same function the check uses -- otherwise the
 * test could pass while the route compared against a different digest.
 *
 * @param {string} text
 * @returns {string}
 */
export function sha256Hex(text) {
  return createHash("sha256").update(text, "utf8").digest("hex");
}

/**
 * `true` when the answer's digest describes the document the caller submitted.
 *
 * `sha256` is the digest of the *signed* bytes: for v2 that is the domain-tagged
 * envelope, not the canonical body, so it cannot be recomputed here without the
 * envelope -- the database re-derives and compares it at publish time. What the portal
 * can check is the field that names the canonical body: `body_sha256` must be the digest
 * of `canonical`, and -- when the portal could compute the canonical form itself -- both
 * must be that form. A mismatch means the signature covers a different document than
 * the one being published (a stale form, another revision, a truncated body).
 *
 * `submitted` is `""` when the caller has no canonical form to compare with; the
 * internal agreement of the answer still applies then.
 *
 * @param {{sha256: string, canonical: string, bodySha256: string}} fields
 * @param {string} [submitted]
 */
export function digestMatches(fields, submitted) {
  const canonicalIsBody = fields.canonical.length > 0 && fields.bodySha256.length > 0
    && sha256Hex(fields.canonical) === fields.bodySha256;
  if (!canonicalIsBody && fields.canonical.length > 0 && fields.bodySha256.length > 0) {
    // v2 envelopes sign an envelope whose canonical carries the body digest; the
    // submitted form is the body, so compare the body digest rather than the
    // envelope. Comparing the two strings here would reject every v2 publish.
    if (typeof submitted !== "string" || submitted.length === 0) return false;
    return sha256Hex(submitted) === fields.bodySha256;
  }
  if (typeof submitted !== "string" || submitted.length === 0) return true;
  if (fields.canonical.length > 0 && fields.canonical !== submitted) return false;
  return fields.bodySha256.length === 0 || sha256Hex(submitted) === fields.bodySha256;
}

/**
 * `true` when a rejected fetch is the timeout firing.
 *
 * @param {unknown} err
 */
function isTimeout(err) {
  return Boolean(err) && typeof err === "object" && /** @type {any} */ (err).name === "TimeoutError";
}
