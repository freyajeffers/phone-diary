/**
 * Fetch a portal-owned HTTP endpoint with SSRF-safe redirect handling and a deadline.
 *
 * Internal endpoints must not follow a redirect to a different host, and a stalled
 * dependency must not hold a page request forever. Callers may provide a fetch
 * implementation for deterministic tests.
 *
 * @param {string | URL} url
 * @param {RequestInit & {fetchImpl?: typeof fetch, timeoutMs?: number}} [options]
 * @returns {Promise<Response>}
 */
export function safeInternalFetch(url, options = {}) {
  const {
    fetchImpl = fetch,
    timeoutMs = 10_000,
    signal: callerSignal,
    ...init
  } = options;
  const boundedMs = Number.isFinite(timeoutMs)
    ? Math.min(Math.max(Math.round(timeoutMs), 1), 2_147_483_647)
    : 10_000;
  const timeoutSignal = AbortSignal.timeout(boundedMs);
  const signal = callerSignal
    ? AbortSignal.any([callerSignal, timeoutSignal])
    : timeoutSignal;
  return fetchImpl(url, { ...init, redirect: "error", signal });
}
