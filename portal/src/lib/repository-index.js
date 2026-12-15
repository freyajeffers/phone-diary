// @ts-check
/**
 * Reading the repository's `index-v2.json` from the portal (KB-W12-02D).
 *
 * The portal needs the candidate release to show a parent what she is being asked to pin:
 * version name, version code, SHA-256, signer. It reads the same file the phone reads, from the
 * same host, and stops there.
 *
 * What this deliberately does **not** do is decide anything security-shaped. The index is not
 * signature-verified here — that is `entry.jar` against the phone's pinned repository key, done
 * on the phone before a byte is downloaded — and nothing the portal reads can authorise an
 * install. The pin the parent writes is the authority, and it is the phone that checks the
 * archive against it. So the page says "the repository advertises", and the pin says "our
 * family approved".
 *
 * The fetch is bounded in time and size, and one host is allowed: the same repository
 * `SelfUpdatePolicy.repositoryBaseUrl` on the phone will accept, so the portal can never show a
 * candidate from somewhere the phone would refuse to look.
 */

import { REPOSITORY_URL } from "./updates.js";

export const INDEX_TIMEOUT_MS = 4000;
export const INDEX_MAX_BYTES = 2 * 1024 * 1024;

/**
 * The URL this module will fetch, or null.
 *
 * Exact match on the one repository the phone is compiled to trust, normalised for a trailing
 * slash — a `http://`, a different host or a path trick is refused rather than fetched, because
 * a page that shows a candidate from an unvetted host is a social-engineering surface even
 * though the phone would ignore it.
 *
 * @param {unknown} candidate
 * @returns {string|null}
 */
export function trustedRepositoryBase(candidate) {
  const raw = String(candidate ?? REPOSITORY_URL).trim();
  const normalized = `${raw.replace(/\/+$/, "")}/`;
  return normalized === REPOSITORY_URL ? normalized : null;
}

/**
 * `index-v2.json`, or a reason it could not be read.
 *
 * One sentence per failure rather than the transport's own words: a parent reading this page
 * cannot act on `ECONNREFUSED`, and the page has somewhere calmer to put "we could not read the
 * repository right now".
 *
 * @param {{repositoryBase?: unknown, fetchImpl?: typeof fetch, timeoutMs?: number,
 *          maxBytes?: number}} options
 * @returns {Promise<{ok: true, index: any} | {ok: false, reason: string}>}
 */
export async function fetchRepositoryIndex({
  repositoryBase,
  fetchImpl = fetch,
  timeoutMs = INDEX_TIMEOUT_MS,
  maxBytes = INDEX_MAX_BYTES,
} = {}) {
  const base = trustedRepositoryBase(repositoryBase);
  if (!base) return { ok: false, reason: "untrusted_repository" };
  let response;
  try {
    response = await fetchImpl(`${base}index-v2.json`, {
      method: "GET",
      headers: { Accept: "application/json" },
      redirect: "error",
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch (error) {
    const name = error && typeof error === "object" ? /** @type {any} */ (error).name : "";
    return { ok: false, reason: name === "TimeoutError" ? "timeout" : "unreachable" };
  }
  if (!response.ok) return { ok: false, reason: "unreachable" };
  let text;
  try {
    const bytes = await response.arrayBuffer();
    if (bytes.byteLength > maxBytes) return { ok: false, reason: "too_large" };
    text = new TextDecoder().decode(bytes);
  } catch {
    return { ok: false, reason: "unreachable" };
  }
  try {
    return { ok: true, index: JSON.parse(text) };
  } catch {
    return { ok: false, reason: "not_json" };
  }
}
