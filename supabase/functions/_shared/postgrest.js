// @ts-check
// A PostgREST client small enough to audit.
//
// Why this exists at all: the Edge Functions used to import a CDN-hosted
// `@supabase/supabase-js` module at runtime (R10-SC-04). A runtime import from a
// third-party CDN means the code that runs on a request is whatever that CDN
// serves that day, and the module that holds SUPABASE_SERVICE_ROLE_KEY is not
// the place to accept a moving dependency.
//
// What is actually needed from that client is one call: POST an RPC with a
// bearer token and read its JSON. That is a `fetch` with three headers, so it
// is written here rather than imported. Nothing in this file is Supabase
// specific beyond the URL shape `/rest/v1/rpc/<name>`.

/** The shape PostgREST returns for a failed request. */
/**
 * @typedef {{code: string, message: string, details?: string | null, hint?: string | null}} RestError
 */

/**
 * @param {object} options
 * @param {string} options.url                 project URL, e.g. https://xyz.supabase.co
 * @param {string} [options.apiKey]            the project's anon/service key
 * @param {string} [options.authorization]     full Authorization header value, when the
 *                                             caller acts for a user
 * @param {typeof fetch} [options.fetchImpl]
 * @param {number} [options.timeoutMs]
 */
export function createRestClient({
  url,
  apiKey = "",
  authorization = "",
  fetchImpl = fetch,
  timeoutMs = 10_000,
}) {
  const base = String(url ?? "").replace(/\/+$/, "");
  if (base === "") throw new Error("rest client: project url required");

  /**
   * Call a PostgREST RPC. Never throws for a refused request: the caller gets
   * `{data, error}` exactly like the library it replaces, because every call
   * site already decides what an error means.
   *
   * @param {string} name
   * @param {Record<string, unknown>} [args]
   * @returns {Promise<{data: unknown, error: RestError | null}>}
   */
  async function rpc(name, args = {}) {
    if (!/^[a-z0-9_]+$/i.test(name)) {
      // The name is interpolated into a URL; a path segment that can carry
      // `../` or `?` is not a function name.
      return { data: null, error: { code: "PGRST000", message: "invalid rpc name" } };
    }

    const headers = new Headers({ accept: "application/json" });
    headers.set("content-type", "application/json");
    if (apiKey) headers.set("apikey", apiKey);
    if (authorization) headers.set("authorization", authorization);

    let response;
    try {
      response = await fetchImpl(`${base}/rest/v1/rpc/${name}`, {
        method: "POST",
        headers,
        body: JSON.stringify(args ?? {}),
        signal: AbortSignal.timeout(timeoutMs),
      });
    } catch (err) {
      const timedOut = Boolean(err) && /** @type {any} */ (err).name === "TimeoutError";
      return {
        data: null,
        error: { code: "PGRST000", message: timedOut ? "rpc timeout" : "rpc transport failed" },
      };
    }

    let body = null;
    const text = await response.text();
    if (text.length > 0) {
      try {
        body = JSON.parse(text);
      } catch {
        // A gateway error page is not a PostgREST error; say so without
        // forwarding the page, which can name infrastructure.
        return {
          data: null,
          error: { code: "PGRST000", message: `rpc returned HTTP ${response.status}` },
        };
      }
    }

    if (!response.ok) {
      const error = /** @type {Partial<RestError> | null} */ (body);
      return {
        data: null,
        error: {
          code: String(error?.code ?? "PGRST000"),
          message: String(error?.message ?? `rpc returned HTTP ${response.status}`),
          details: error?.details ?? null,
          hint: error?.hint ?? null,
        },
      };
    }

    return { data: body, error: null };
  }

  return { rpc, url: base };
}
