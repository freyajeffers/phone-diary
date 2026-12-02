// Stable HTTP mapping for errors returned by the caller-scoped PostgREST RPC.
// Backend messages and details are diagnostics, not an API contract for browsers.

/** @param {{code?: string, message?: string}|null|undefined} error */
export function classifyCanonicalError(error) {
  const code = String(error?.code ?? "");
  const message = String(error?.message ?? "");
  const tokenFailure = ["PGRST301", "PGRST302"].includes(code)
    || /\b(jwt|token|authorization)\b.*\b(expired|invalid|missing|malformed|verify)/i.test(message)
    || /no suitable key/i.test(message);

  if (tokenFailure) return { status: 401, error: "unauthorized" };
  if (code === "PT403" || code === "PT404") return { status: 403, error: "not_authorized" };
  return { status: 400, error: "invalid_request" };
}
