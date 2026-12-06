// @ts-check
// Wake-up delivery: one HTTP POST to a UnifiedPush distributor endpoint.
//
// Separated from the function entry point so the mechanism can be executed and
// asserted without Deno: notify-push supplies policy (who to notify, what to
// record), this supplies the request.

import { encryptWebPush } from "./webpush.js";
import { encodeParentPush } from "./push-copy.js";

/**
 * Reject endpoints that could reach a private network or a cloud metadata
 * service. Distributor URLs come from a device-owned table, so the Edge
 * Function must not trust them as ordinary public URLs.
 *
 * This checks the URL's literal address. A public hostname that resolves to a
 * private address is still a risk at the network layer; egress policy must
 * cover that case, and redirects are disabled so a public host cannot redirect
 * us there after this check.
 *
 * @param {string} endpoint
 * @returns {URL}
 */
export function validateEndpoint(endpoint) {
  /** @type {URL} */
  let url;
  try {
    url = new URL(endpoint);
  } catch {
    throw new Error("unsupported push endpoint: malformed URL");
  }
  if (url.protocol !== "https:" || url.username || url.password) {
    throw new Error("unsupported push endpoint: HTTPS without credentials required");
  }

  const host = url.hostname.toLowerCase().replace(/^\[|\]$/g, "");
  if (host === "localhost" || host.endsWith(".localhost") || host.endsWith(".internal")) {
    throw new Error("unsupported push endpoint: local hostname");
  }

  const v4 = host.match(/^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/);
  if (v4) {
    const [a, b] = v4.slice(1).map(Number);
    if (
      a === 0 || // 0.0.0.0/8, including this host
      a === 10 ||
      (a === 100 && b >= 64 && b <= 127) || // carrier NAT
      a === 127 ||
      (a === 169 && b === 254) || // link-local, incl. cloud metadata
      (a === 172 && b >= 16 && b <= 31) ||
      (a === 192 && b === 168) ||
      (a === 198 && (b === 18 || b === 19)) ||
      a >= 224
    ) {
      throw new Error("unsupported push endpoint: private or reserved address");
    }
    if (v4.slice(1).some((part) => Number(part) > 255)) {
      throw new Error("unsupported push endpoint: malformed address");
    }
  } else if (host.includes(":")) {
    const v6 = host.split("%")[0];
    if (
      v6 === "::" ||
      v6 === "::1" ||
      /^f[cd]/.test(v6) || // unique local
      /^fe[89ab]/.test(v6) || // link-local
      /^::ffff:/.test(v6)
    ) {
      throw new Error("unsupported push endpoint: private or reserved address");
    }
  }
  return url;
}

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
 * @param {string} [opts.ttl]      seconds the distributor may hold the message
 * @param {string} [opts.urgency]  WebPush Urgency header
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
  ttl = "900",
  urgency = "high",
}) {
  try {
    // Validate before encryption or any network call. The endpoint is a
    // device-owned string, and a blocked one must cost nothing: the RFC 8291
    // path generates an ECDH key pair and imports the user agent's key, which
    // is wasted work on a URL that will never be contacted (T23). This runs
    // before the first byte of payload is touched, so the ordering is visible
    // from outside as well — an invalid key pair plus a private endpoint
    // reports the endpoint, not the key.
    const target = validateEndpoint(endpoint);

    /** @type {Record<string,string>} */
    const headers = {
      TTL: ttl,
      Urgency: urgency,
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

    const res = await fetchImpl(target.href, {
      method: "POST",
      headers,
      // A public host must not be able to redirect us to a private address
      // after validation. "error" makes a redirect a delivery failure rather
      // than a new request we did not vet.
      redirect: "error",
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

/**
 * Deliver one parent-facing alert through the same vetted POST path.
 *
 * This is the only place parent copy becomes a request. It keeps the two push
 * kinds physically apart: a device wake is WAKE_PAYLOAD, chosen by deliverWake's
 * default, while everything here is built by push-copy.js and can never fall
 * back to the wake marker. The copy is formatted before the call, so a payload
 * that cannot fit the budget is refused without contacting anything.
 *
 * Parent alerts are lower urgency than a wake: a wake is waiting on a command,
 * an alert is news. They are held longer too — a parent who checks her phone an
 * hour later should still see the sentence rather than a stale-only notice.
 *
 * @param {object} opts
 * @param {string} opts.endpoint
 * @param {import("./push-copy.js").ParentAlert} opts.alert
 * @param {string|null} [opts.authSecret]
 * @param {string|null} [opts.p256dh]
 * @param {string|null} [opts.auth]
 * @param {typeof fetch} [opts.fetchImpl]
 * @param {number} [opts.timeoutMs]
 * @returns {Promise<{ok: boolean, status: number, detail: string,
 *   copy: import("./push-copy.js").ParentPush, bytes: number, truncated: boolean}>}
 */
export async function deliverParentAlert({
  endpoint,
  alert,
  authSecret = null,
  p256dh = null,
  auth = null,
  fetchImpl = fetch,
  timeoutMs = 8000,
}) {
  const encoded = encodeParentPush(alert);
  const delivery = await deliverWake({
    endpoint,
    authSecret,
    p256dh,
    auth,
    payload: encoded.payload,
    fetchImpl,
    timeoutMs,
    ttl: "3600",
    urgency: "normal",
  });
  return { ...delivery, copy: encoded.copy, bytes: encoded.bytes, truncated: encoded.truncated };
}
