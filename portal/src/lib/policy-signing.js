/**
 * Call sign-policy without exposing transport or provider details to a parent.
 * The caller receives only a stable reason and can render a retry action.
 *
 * @param {{
 *   url: string,
 *   request: Record<string, unknown>,
 *   headers?: Record<string, string>,
 *   fetchImpl?: typeof fetch,
 * }} options
 */
export async function requestPolicySignature({
  url,
  request,
  headers = {},
  fetchImpl = fetch,
}) {
  let response;
  try {
    response = await fetchImpl(url, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...headers },
      body: JSON.stringify(request),
    });
  } catch {
    return { ok: false, reason: "unavailable" };
  }

  let body;
  try {
    body = await response.json();
  } catch {
    return { ok: false, reason: "unavailable" };
  }

  if (!response.ok || typeof body?.signature !== "string" || body.signature.length === 0) {
    return { ok: false, reason: "rejected" };
  }
  return { ok: true, signed: body };
}
