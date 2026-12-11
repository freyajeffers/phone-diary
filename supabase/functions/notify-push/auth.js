// Who may ask notify-push to wake phones.
//
// Two callers, one door:
//
//   * the platform's service-role key — what a scheduled invocation from inside Supabase
//     would present, and what the function used to be driven by;
//   * `NOTIFY_PUSH_WEBHOOK_SECRET` — what `deploy/systemd/pd-flush.timer` presents.
//
// The second exists because KB-S0-1A3 removed the service-role key from Vault. The flush
// used to run in Postgres with that key in a table inside the database it bypasses; now it
// runs from the host and holds only a secret that can do nothing but wake phones.
//
// Kept in its own module, with no Deno API in it, so the decision can be tested with
// `node --test` (see auth.test.mjs) instead of only inside an edge runtime.

/**
 * Compare two strings without returning early on the first different byte.
 *
 * A caller who can time this response could otherwise learn a secret one character at a
 * time. Length is still observable — it always is, since the header has to arrive — and the
 * secrets here are long, so that is the whole of the exposure.
 *
 * @param {string | null | undefined} a
 * @param {string | null | undefined} b
 * @returns {boolean}
 */
export function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length === 0 || b.length === 0) {
    return false;
  }
  const left = new TextEncoder().encode(a);
  const right = new TextEncoder().encode(b);
  let diff = left.length ^ right.length;
  const width = Math.max(left.length, right.length);
  for (let index = 0; index < width; index += 1) {
    diff |= (left[index] ?? 0) ^ (right[index] ?? 0);
  }
  return diff === 0;
}

/**
 * The bearer token in an `Authorization` header, or null.
 *
 * The scheme is matched case-insensitively because HTTP says it is case-insensitive and a
 * caller that sends `bearer` means the same thing as one that sends `Bearer`.
 *
 * @param {string | null | undefined} header
 * @returns {string | null}
 */
export function bearerToken(header) {
  if (typeof header !== "string") return null;
  const match = /^\s*bearer\s+(.+?)\s*$/i.exec(header);
  return match ? match[1] : null;
}

/**
 * May this caller invoke notify-push?
 *
 * @param {string | null | undefined} authorization the request's header
 * @param {{serviceKey?: string | null, webhookSecret?: string | null}} secrets
 * @returns {boolean}
 */
export function pushCallerAllowed(authorization, { serviceKey, webhookSecret } = {}) {
  const token = bearerToken(authorization);
  if (token === null) return false;
  return constantTimeEqual(token, serviceKey) || constantTimeEqual(token, webhookSecret);
}
