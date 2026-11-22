// @ts-check
// Wake-up delivery: one HTTP POST to a UnifiedPush distributor endpoint.
//
// Separated from the function entry point so the mechanism can be executed and
// asserted without Deno: notify-push supplies policy (who to notify, what to
// record), this supplies the request.

import { encryptWebPush } from "./webpush.js";

/** Content-free wake marker. No device, command, or family identifiers. */
export const WAKE_PAYLOAD = new TextEncoder().encode(JSON.stringify({ v: 1, t: "sync" }));

/**
 * @param {object} opts
 * @param {string} opts.endpoint
 * @param {string|null} [opts.authSecret]
 * @param {string|null} [opts.p256dh]
 * @param {string|null} [opts.auth]
 * @param {Uint8Array} [opts.payload]
 * @param {typeof fetch} [opts.fetchImpl]
 * @param {number} [opts.timeoutMs]
 * @returns {Promise<{ok: boolean, status: number, detail: string}>}
 */
export async function deliverWake({
  endpoint,
  authSecret = null,
  p256dh = null,
  auth = null,
  payload = WAKE_PAYLOAD,
  fetchImpl = fetch,
  timeoutMs = 8000,
}) {
  /** @type {Record<string,string>} */
  const headers = {
    TTL: "900",
    Urgency: "high",
    "Content-Type": "application/json",
  };

  let body = payload;

  // RFC 8291 when the distributor issued WebPush keys; plain body otherwise
  // (ntfy-style distributors accept an unencrypted POST).
  if (p256dh && auth) {
    const encrypted = await encryptWebPush({ plaintext: payload, p256dh, auth });
    body = encrypted.body;
    headers["Content-Type"] = "application/octet-stream";
    headers["Content-Encoding"] = "aes128gcm";
  }

  if (authSecret) headers["Authorization"] = `Bearer ${authSecret}`;

  try {
    const res = await fetchImpl(endpoint, {
      method: "POST",
      headers,
      // Both runtimes accept a Uint8Array body; lib.dom's BodyInit union does
      // not include it, so the cast is for the type checker only.
      body: /** @type {BodyInit} */ (body),
      signal: AbortSignal.timeout(timeoutMs),
    });

    if (res.ok) return { ok: true, status: res.status, detail: "delivered" };

    // 404/410 mean the subscription is gone for good; anything else may be
    // transient, so the caller decides from the status.
    return { ok: false, status: res.status, detail: `HTTP ${res.status}` };
  } catch (err) {
    return { ok: false, status: 0, detail: String(err).slice(0, 160) };
  }
}
