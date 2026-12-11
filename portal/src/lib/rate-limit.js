// @ts-check
/**
 * Fixed-window rate limiting, for the endpoints an anonymous caller can reach.
 *
 * `/attest` is reachable by anyone who can reach the portal and does real cryptography per
 * request; the sign-in routes send mail, spend tokens and mint sessions; a deletion receipt is
 * a bearer code in a URL. Each of those needs a ceiling an operator can explain ("five a
 * quarter hour") rather than a shape that smooths bursts. A caller that hits the limit is told
 * how long to wait, which is the only useful answer.
 *
 * In memory, deliberately. The portal is one process and these endpoints are used during
 * enrollment and sign-in; a shared store would be a second thing to run for no benefit. A
 * restart forgets the counters, which resets the allowance — acceptable for a limit whose job
 * is to bound a flood, not to meter a quota.
 *
 * The two defects this file used to have are both about memory and identity:
 *
 *   - **Unbounded growth.** The map was pruned only once it already held `maxKeys` live
 *     entries, and only of *expired* ones — so a flood from many addresses inside one window
 *     grew it without limit, which is the denial of service the limiter exists to prevent.
 *     Entries are now evicted least-recently-used first, and a hit moves its key to the
 *     young end, so the map has a hard ceiling and the keys it loses are the cold ones.
 *   - **A spoofable address.** `cf-connecting-ip` was believed unconditionally, and the socket
 *     behind a tunnel is loopback for every request — so a direct caller could pick their own
 *     bucket and the whole tunnel could collapse into one. The header is read only when the
 *     operator says a Cloudflare proxy is in front (`PORTAL_TRUST_CF_PROXY=1`); otherwise the
 *     socket address decides. (`R12-PT-05`.)
 */

/**
 * @param {{limit: number, windowMs: number, now?: () => number, maxKeys?: number}} options
 */
export function createRateLimiter({ limit, windowMs, now = () => Date.now(), maxKeys = 5000 }) {
  /** Insertion order is recency order: a hit is deleted and re-set, so the first key is cold. */
  /** @type {Map<string, {count: number, resetAt: number}>} */
  const buckets = new Map();

  /**
   * Counts one request for `key`.
   *
   * @param {string} key
   * @returns {{allowed: boolean, remaining: number, retryAfterSeconds: number}}
   */
  function check(key) {
    const at = now();
    prune(at);

    const bucket = buckets.get(key);
    if (!bucket || bucket.resetAt <= at) {
      remember(key, { count: 1, resetAt: at + windowMs });
      return { allowed: true, remaining: limit - 1, retryAfterSeconds: 0 };
    }
    if (bucket.count >= limit) {
      // A refused request still counts as a touch: a caller hammering the endpoint should not
      // be able to push their own bucket out of the map and start again.
      remember(key, bucket);
      return {
        allowed: false,
        remaining: 0,
        retryAfterSeconds: Math.max(1, Math.ceil((bucket.resetAt - at) / 1000)),
      };
    }
    bucket.count += 1;
    remember(key, bucket);
    return { allowed: true, remaining: limit - bucket.count, retryAfterSeconds: 0 };
  }

  /**
   * Stores a bucket as the most recently used, keeping the map under its ceiling.
   *
   * @param {string} key
   * @param {{count: number, resetAt: number}} bucket
   */
  function remember(key, bucket) {
    // delete-then-set is what makes Map's insertion order an LRU order; without it a key that
    // is used constantly still looks like the oldest one.
    buckets.delete(key);
    buckets.set(key, bucket);
    while (buckets.size > maxKeys) {
      const oldest = buckets.keys().next();
      if (oldest.done) break;
      buckets.delete(oldest.value);
    }
  }

  /**
   * Drops windows that have already closed, so a quiet portal does not hold yesterday's
   * addresses.
   *
   * @param {number} at
   */
  function prune(at) {
    if (buckets.size === 0) return;
    // Cheap first pass: expired entries are the only ones that can go without affecting a
    // live decision. The ceiling in `remember` is what bounds the floor.
    if (buckets.size < maxKeys / 2) return;
    for (const [key, bucket] of buckets) {
      if (bucket.resetAt <= at) buckets.delete(key);
    }
  }

  return { check, size: () => buckets.size, limit, windowMs };
}

/**
 * The client's address as the portal sees it.
 *
 * Behind Cloudflare every request arrives from the tunnel, whose socket address is loopback —
 * so trusting the socket alone would put every parent in one bucket, and trusting the header
 * alone would let any direct caller choose their own. Which of those is true is a deployment
 * fact, so the operator states it: `PORTAL_TRUST_CF_PROXY=1` means "a proxy that sets
 * `cf-connecting-ip` is in front of me", and only then is the header read.
 *
 * @param {{header: (name: string) => string | undefined}} request
 * @param {string|null} remoteIp
 * @param {boolean} [trustCfProxy]
 */
export function clientKey(request, remoteIp, trustCfProxy = false) {
  if (trustCfProxy) {
    const forwarded = String(request.header("cf-connecting-ip") ?? "").trim();
    // A header value with a comma, a space or a colon is several addresses or something that
    // is not an address; the socket is the safer answer for all of them.
    if (/^[0-9a-fA-F.:]{2,45}$/.test(forwarded)) return forwarded;
  }
  return remoteIp ?? "unknown";
}
