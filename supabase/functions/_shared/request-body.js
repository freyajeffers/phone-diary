// Bounded request bodies for the Edge Functions (R5-04).
//
// `await req.json()` and `await req.text()` read until the client stops sending, so a caller
// with the function URL can make the isolate hold as much memory as it can send. Both
// functions take a small JSON object — a policy publish or a list of device ids — so 64 KiB
// is far more than any real request needs and far less than a memory-exhaustion attempt.
//
// `content-length` is a claim, not a fact (a chunked request has none), so the limit is
// enforced again on the bytes actually read. One module, no Deno API in it, so
// `request_body.test.mjs` can prove the boundary under Node.

/** The largest body either function will read. */
export const MAX_REQUEST_BODY_BYTES = 64 * 1024;

/**
 * Read a request body no larger than `limit` bytes.
 *
 * @param {Request} req
 * @param {number} [limit]
 * @returns {Promise<{ok: true, text: string} | {ok: false, status: number, error: string}>}
 */
export async function readBoundedBody(req, limit = MAX_REQUEST_BODY_BYTES) {
  const declared = Number(req.headers.get("content-length") ?? "");
  if (Number.isFinite(declared) && declared > limit) {
    return { ok: false, status: 413, error: "payload_too_large" };
  }
  if (!req.body) return { ok: true, text: "" };

  const reader = req.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > limit) {
        await reader.cancel().catch(() => {});
        return { ok: false, status: 413, error: "payload_too_large" };
      }
      chunks.push(value);
    }
  } catch {
    return { ok: false, status: 400, error: "invalid_body" };
  }

  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return { ok: true, text: new TextDecoder().decode(bytes) };
}
