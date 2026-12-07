// @ts-check
/**
 * A fixed-window rate limiter for the two unauthenticated attestation endpoints.
 *
 * `/attest` is reachable by anyone who can reach the portal, and it does real
 * cryptography per request: a forged chain costs the server an ECDSA verification per
 * certificate. The limit is what keeps that from being a way to spend the host's CPU.
 *
 * Fixed windows, not a token bucket: the point is a ceiling an operator can explain
 * ("thirty a minute") rather than a shape that smooths bursts. A caller that hits the
 * limit is told how long to wait, which is the only useful answer.
 *
 * In memory, deliberately. The portal is one process and these endpoints are only used
 * during enrollment; a shared store would be a second thing to run for no benefit. A
 * restart forgets the counters, which resets the allowance — acceptable for a limit
 * whose job is to bound a flood, not to meter a quota.
 */

/**
 * @param {{limit: number, windowMs: number, now?: () => number, maxKeys?: number}} options
 */
export function createRateLimiter({ limit, windowMs, now = () => Date.now(), maxKeys = 5000 }) {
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
      buckets.set(key, { count: 1, resetAt: at + windowMs });
      return { allowed: true, remaining: limit - 1, retryAfterSeconds: 0 };
    }
    if (bucket.count >= limit) {
      return {
        allowed: false,
        remaining: 0,
        retryAfterSeconds: Math.max(1, Math.ceil((bucket.resetAt - at) / 1000)),
      };
    }
    bucket.count += 1;
    return { allowed: true, remaining: limit - bucket.count, retryAfterSeconds: 0 };
  }

  /**
   * Drops expired buckets so a long-lived portal does not accumulate one entry per IP.
   *
   * @param {number} at
   */
  function prune(at) {
    if (buckets.size < maxKeys) return;
    for (const [key, bucket] of buckets) {
      if (bucket.resetAt <= at) buckets.delete(key);
    }
  }

  return { check, size: () => buckets.size };
}

/**
 * The client's address as the portal sees it.
 *
 * `cf-connecting-ip` is what cloudflared sets, and the socket address behind it is
 * loopback for every request through the tunnel — so trusting the socket alone would put
 * every parent in one bucket. The header is only read because it is the deployment's own
 * proxy that sets it; a direct request cannot forge it in front of cloudflared.
 *
 * @param {{header: (name: string) => string | undefined}} request
 * @param {string|null} remoteIp
 */
export function clientKey(request, remoteIp) {
  return request.header("cf-connecting-ip") ?? remoteIp ?? "unknown";
}
