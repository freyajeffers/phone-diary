// @ts-check
// Reading a request body with a hard ceiling.
//
// Every limit here is enforced by counting bytes as they arrive, never by trusting
// `Content-Length`. A chunked request declares no length at all, and a request that lies
// about its length is exactly the one a cap is for: the handler used to call
// `c.req.text()` / `c.req.parseBody()`, which buffer whatever they are given, so a single
// POST could hold a worker's heap until the process died. The reader is cancelled the
// moment the cap is passed — the rest of the body is never read into memory.

/** A request body that is larger than the route accepts. Carries its own status. */
export class BodyTooLargeError extends Error {
  /** @param {number} limitBytes */
  constructor(limitBytes) {
    super(`request body exceeds ${limitBytes} bytes`);
    this.name = "BodyTooLargeError";
    this.limitBytes = limitBytes;
  }
}

// A portal form is a handful of short fields. 256 KiB is two orders of magnitude more than
// the largest one (the advanced policy editor, whose raw JSON box a parent pastes into).
export const MAX_FORM_BYTES = 256 * 1024;
// A sneakernet bundle is capped at 4 MiB by the container itself (lib/sneakernet.js), and
// the multipart envelope adds the passphrase and the boundary. This is the envelope's cap.
export const MAX_MULTIPART_BYTES = 5 * 1024 * 1024;
// A JSON body the portal posts to itself: two tokens. The attestation route has its own,
// larger cap because a certificate chain is not a token (owned by the attestation card).
export const MAX_JSON_BYTES = 64 * 1024;

/**
 * Reads a request body into one Buffer, refusing past `maxBytes`.
 *
 * The `Content-Length` header is checked first when it is present, because refusing a
 * declared 40 MB before reading a byte is cheap; it is never the only check, because the
 * header is a claim. The streaming count is the authority.
 *
 * @param {Request} req
 * @param {number} maxBytes
 * @returns {Promise<Buffer>}
 */
export async function readBodyLimited(req, maxBytes) {
  const declared = Number(req.headers.get("content-length") ?? "");
  if (Number.isFinite(declared) && declared > maxBytes) throw new BodyTooLargeError(maxBytes);

  const body = req.body;
  if (!body) return Buffer.alloc(0);
  const reader = body.getReader();
  /** @type {Buffer[]} */
  const chunks = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    if (!value) continue;
    total += value.byteLength;
    if (total > maxBytes) {
      // Cancelling is what makes the cap a limit on work as well as on memory: without
      // it the sender keeps pushing bytes into a socket nobody is reading.
      await reader.cancel().catch(() => {});
      throw new BodyTooLargeError(maxBytes);
    }
    chunks.push(Buffer.from(value.buffer, value.byteOffset, value.byteLength));
  }
  return Buffer.concat(chunks);
}

/**
 * Parses a `multipart/form-data` body into a `FormData`, from bytes that were already
 * counted against a cap.
 *
 * The alternative — `c.req.parseBody()` — does its own unbounded buffering before the
 * route can look at a single field, which is why the check on `file.size` inside the
 * sneakernet route could never have stopped anything. Parsing from the buffered copy also
 * keeps the boundary handling in the platform's hands instead of this file's.
 *
 * @param {Request} req
 * @param {number} maxBytes
 * @returns {Promise<FormData>}
 */
export async function readMultipart(req, maxBytes) {
  const bytes = await readBodyLimited(req, maxBytes);
  const type = req.headers.get("content-type") ?? "";
  // A Request constructed around a buffered body re-sends those bytes, and its
  // `formData()` is undici's multipart parser: the same one `parseBody()` uses.
  const replay = new Request("http://portal.invalid/", {
    method: "POST",
    headers: { "content-type": type },
    body: new Uint8Array(bytes),
  });
  return replay.formData();
}

/**
 * One form field from whichever body the request carried.
 *
 * Routes ask for `formValue(c, name)`; the token check and the flash messages ask here.
 * Both shapes are consulted so a urlencoded form and a multipart upload are read by the
 * same name, and a `File` (which is not text) reads as "".
 *
 * @param {FormData|URLSearchParams|null|undefined} body
 * @param {string} name
 * @returns {string}
 */
export function fieldOf(body, name) {
  if (!body) return "";
  if (body instanceof URLSearchParams) return body.get(name) ?? "";
  const value = body.get(name);
  return typeof value === "string" ? value : "";
}
