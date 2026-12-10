// @ts-check
// The correlation id for one request, carried without threading it through every
// function signature.
//
// `append_audit()` in SQL already reads `x-request-id` from PostgREST's
// `request.headers` and stores it beside the entry. Until this existed, the portal
// never sent one, so every READ_SENSITIVE_DATA row carried NULL and a parent asking
// "who looked at this, and when" could not be joined to a portal log line. The
// AsyncLocalStorage store is what lets `clientFor()` attach the id even though it is
// constructed several calls below the middleware.

import { AsyncLocalStorage } from "node:async_hooks";

/** @type {AsyncLocalStorage<{requestId: string}>} */
const store = new AsyncLocalStorage();

/** @returns {string} the id of the request being served, or "" outside one */
export function currentRequestId() {
  return store.getStore()?.requestId ?? "";
}

/**
 * Runs `fn` with `requestId` available to `currentRequestId()`.
 * @template T
 * @param {string} requestId
 * @param {() => T} fn
 * @returns {T}
 */
export function runWithRequestId(requestId, fn) {
  return store.run({ requestId }, fn);
}

/**
 * Headers to attach to a backend call made on behalf of the current request.
 * Empty outside a request, so a background job cannot label its writes with a
 * stale id.
 * @param {Record<string, string>} [base]
 * @returns {Record<string, string>}
 */
export function requestIdHeaders(base = {}) {
  const requestId = currentRequestId();
  return requestId ? { ...base, "x-request-id": requestId } : { ...base };
}
