import { POLICY_SIGN_TIMEOUT_MS } from "./policy-errors.js";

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
  fetchImpl = fetch,
  timeoutMs = POLICY_SIGN_TIMEOUT_MS,
}) {
  const bound = Number.isFinite(timeoutMs) && timeoutMs > 0 ? Math.round(timeoutMs) : POLICY_SIGN_TIMEOUT_MS;

  let response;
  try {
    response = await fetchImpl(url, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...headers },
      body: JSON.stringify(request),
      signal: AbortSignal.timeout(bound),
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

  const signedFields = ["signature", "key_id", "sha256", "canonical"];
  if (!response.ok || signedFields.some((field) => typeof body?.[field] !== "string" || body[field].length === 0)) {
    return { ok: false, reason: "rejected" };
  }
  return { ok: true, signed: body };
}

/**
 * `true` when a rejected fetch is the timeout firing.
 *
 * @param {unknown} err
 */
function isTimeout(err) {
  return Boolean(err) && typeof err === "object" && /** @type {any} */ (err).name === "TimeoutError";
}
