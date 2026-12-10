// @ts-check
// Wake-up delivery: one HTTP POST to a UnifiedPush distributor endpoint.
//
// Separated from the function entry point so the mechanism can be executed and
// asserted without Deno: notify-push supplies policy (who to notify, what to
// record), this supplies the request.

import { encryptWebPush } from "./webpush.js";
import { encodeParentPush } from "./push-copy.js";

/**
 * Is this literal address private, loopback, link-local, carrier-NAT,
 * multicast or otherwise not a public unicast destination?
 *
 * Both the URL's own host and every address a hostname resolves to go through
 * this one predicate — one list of ranges, so a range cannot be known to the
 * literal check and forgotten by the resolver check.
 *
 * @param {string} address
 * @returns {boolean}
 */
export function isPrivateOrReservedAddress(address) {
  const host = String(address ?? "").trim().toLowerCase().replace(/^\[|\]$/g, "");

  const v4 = host.match(/^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/);
  if (v4) {
    const octets = v4.slice(1).map(Number);
    if (octets.some((part) => part > 255)) return true;
    const [a, b] = octets;
    return (
      a === 0 || // 0.0.0.0/8, including "this host"
      a === 10 ||
      (a === 100 && b >= 64 && b <= 127) || // carrier NAT
      a === 127 ||
      (a === 169 && b === 254) || // link-local, incl. cloud metadata
      (a === 172 && b >= 16 && b <= 31) ||
      (a === 192 && b === 168) ||
      (a === 198 && (b === 18 || b === 19)) || // benchmarking
      a >= 224 // multicast, reserved, broadcast
    );
  }

  if (host.includes(":")) {
    const v6 = host.split("%")[0];
    if (v6 === "::" || v6 === "::1") return true;
    if (/^f[cd]/.test(v6)) return true; // unique local fc00::/7
    if (/^fe[89ab]/.test(v6)) return true; // link-local fe80::/10
    if (/^ff/.test(v6)) return true; // multicast ff00::/8
    const mapped = /^::ffff:(\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})$/.exec(v6);
    if (mapped) return isPrivateOrReservedAddress(mapped[1]);
    if (/^::ffff:/.test(v6)) return true; // a form we cannot read, so not a destination
    return false;
  }

  return false;
}

/**
 * Reject endpoints that could reach a private network or a cloud metadata
 * service. Distributor URLs come from a device-owned table, so the Edge
 * Function must not trust them as ordinary public URLs.
 *
 * This checks the URL's *literal* address and its shape. A public hostname that
 * resolves to a private address is caught by `assertPublicResolution` below,
 * immediately before the request; redirects are disabled so a public host
 * cannot redirect us there after both checks.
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
  if (isPrivateOrReservedAddress(host)) {
    throw new Error("unsupported push endpoint: private or reserved address");
  }
  return url;
}

/** @param {string} host */
export function isLiteralAddress(host) {
  return /^\d{1,3}(\.\d{1,3}){3}$/.test(host) || host.includes(":");
}

/**
 * Resolve a hostname to its A and AAAA addresses.
 *
 * Deno's resolver is preferred because this code runs in the Edge Runtime; the
 * `node:dns` path exists so the same module can be tested and reused under
 * Node. It is injectable everywhere it is used.
 *
 * @param {string} host
 * @returns {Promise<string[]>}
 */
export async function defaultResolveHost(host) {
  const deno = /** @type {{resolveDns?: (name: string, type: string) => Promise<string[]>} | undefined} */ (
    /** @type {any} */ (globalThis).Deno
  );
  if (deno && typeof deno.resolveDns === "function") {
    /** @type {string[]} */
    const addresses = [];
    let failure = null;
    for (const type of ["A", "AAAA"]) {
      try {
        addresses.push(...await deno.resolveDns(host, type));
      } catch (err) {
        // NXDOMAIN for one family is normal for a v4-only host; both failing is
        // reported by the caller as an unresolvable endpoint.
        failure = err;
      }
    }
    if (addresses.length === 0 && failure) throw failure;
    return addresses;
  }

  // Built at request time so a bundler does not try to resolve a Node builtin
  // into an Edge Runtime bundle. The runtime this runs in has Deno.resolveDns,
  // so this branch is only reached by a test or a tool running under Node.
  const builtin = ["node", "dns", "promises"].join(":");
  const dns = await import(builtin);
  const records = await dns.lookup(host, { all: true, verbatim: true });
  return records.map((record) => record.address);
}

/**
 * Refuse an endpoint whose hostname resolves to any private or reserved
 * address — the DNS-rebinding case (R12-CR-06).
 *
 * A name that resolves to a mix is refused rather than filtered: the fetch that
 * follows picks an address itself, so "one of these is public" is not a promise
 * that the public one is the one contacted. An empty answer is refused too; a
 * name with no address is not a destination.
 *
 * There is a residual window between this resolution and the connection, which
 * only egress filtering closes completely. What this removes is the case that
 * needs no race at all: a stored endpoint pointed at a name the attacker
 * controls and can resolve to 169.254.169.254.
 *
 * @param {URL} url
 * @param {(host: string) => Promise<string[]>} [resolveHost]
 */
export async function assertPublicResolution(url, resolveHost = defaultResolveHost) {
  const host = url.hostname.toLowerCase().replace(/^\[|\]$/g, "");
  if (isLiteralAddress(host)) return;

  /** @type {string[]} */
  let addresses;
  try {
    addresses = await resolveHost(host);
  } catch {
    throw new Error("unsupported push endpoint: hostname does not resolve");
  }
  if (!Array.isArray(addresses) || addresses.length === 0) {
    throw new Error("unsupported push endpoint: hostname does not resolve");
  }
  for (const address of addresses) {
    if (isPrivateOrReservedAddress(address)) {
      throw new Error("unsupported push endpoint: resolves to a private address");
    }
  }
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
 * @param {(host: string) => Promise<string[]>} [opts.resolveHost]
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
  resolveHost = defaultResolveHost,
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
    // A public name that resolves into a private network is the same refusal,
    // discovered one step later: the stored string looked fine (R12-CR-06).
    await assertPublicResolution(target, resolveHost);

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
 * @param {(host: string) => Promise<string[]>} [opts.resolveHost]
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
  resolveHost = defaultResolveHost,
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
    resolveHost,
    ttl: "3600",
    urgency: "normal",
  });
  return { ...delivery, copy: encoded.copy, bytes: encoded.bytes, truncated: encoded.truncated };
}
