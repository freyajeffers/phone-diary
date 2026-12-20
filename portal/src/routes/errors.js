// @ts-check
// Central, deliberately boring HTTP failure responses.

import { BodyTooLargeError } from "../lib/body.js";
import { NotBundleError, WrongPassphraseError } from "../lib/sneakernet.js";
import { randomUUID } from "node:crypto";


/** Return the public shape for an unmatched route without reflecting its URL. */
export function notFoundHandler(c) {
  return c.json({ error: "not_found", message: "resource not found" }, 404);
}

/**
 * One error boundary for every route. Full error objects go to the server log only;
 * clients receive a stable code/message and a correlation id.
 */
export function errorHandler(err, c) {
  const requestId = c.get("requestId") || randomUUID();
  c.header("X-Request-Id", requestId);
  console.error(`portal error [${requestId}]`, err);

  let known = null;
  if (err instanceof BodyTooLargeError) known = { status: 413, code: "too_large", message: "request is too large" };
  else if (err instanceof NotBundleError || err instanceof WrongPassphraseError) {
    known = { status: 400, code: "invalid_bundle", message: "invalid request" };
  }
  if (known) {
    /** @type {Record<string, unknown>} */
    const body = { error: known.code, message: known.message, request_id: requestId };
    if (err instanceof BodyTooLargeError) body.limit_bytes = err.limitBytes;
    return c.json(body, known.status);
  }
  return c.json({ error: "internal", message: "internal server error", request_id: requestId }, 500);
}
