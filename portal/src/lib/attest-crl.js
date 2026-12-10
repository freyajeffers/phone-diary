// @ts-check
/**
 * Google's Key Attestation revocation list (R12-CR-03).
 *
 * Every certificate in an attestation chain must be checked against
 * `https://android.googleapis.com/attestation/status` before its verdict means anything:
 * a leaked attestation key produces chains that verify perfectly, and revocation is what
 * makes them worthless. The list is a JSON object of serial numbers (lowercase hex, no
 * leading zeros) that are revoked or suspended.
 *
 * Two states are dangerous and both are refused here:
 *
 *   * no snapshot at all — a verifier that cannot reach the list cannot say "not
 *     revoked", because it never asked;
 *   * a stale snapshot — the list changes when a key leaks, and `cache-control: max-age`
 *     is the only thing Google says about how fresh it is.
 *
 * The fetch is cached in memory for `max-age` seconds so a burst of enrollments costs one
 * request, and a failure falls back to the last good snapshot only while it is still
 * fresh. Everything is injectable (`fetchImpl`, `now`) so the tests never touch the
 * network and the CLI can read a saved copy.
 */

/** Where Google publishes the list. */
export const GOOGLE_CRL_URL = "https://android.googleapis.com/attestation/status";

/** A snapshot younger than this is usable when the response does not say. */
export const DEFAULT_MAX_AGE_MS = 24 * 60 * 60 * 1000;

/** Clamp what a response may ask us to trust: an hour to a week. */
const MIN_MAX_AGE_MS = 60 * 60 * 1000;
const MAX_MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000;

/** The list is ~190 KB today; a megabyte of entries is not a revocation list. */
const MAX_BYTES = 4 * 1024 * 1024;

/** Bounds the work a hostile or corrupt document can cause. */
const MAX_ENTRIES = 200_000;

/**
 * @typedef {{ok: true, entries: Set<string>, fetchedAt: number, maxAgeMs: number}
 *   | {ok: false, reason: string}} RevocationSnapshot
 */

/**
 * Normalises a serial number the way the schema requires: lowercase hex, leading zeros
 * stripped. The CRL's own pattern is `^[a-f1-9][a-f0-9]*$`, so a leading zero is never
 * part of a key.
 *
 * @param {string} value
 */
export function normaliseSerial(value) {
  const hex = value.trim().toLowerCase();
  if (!/^[0-9a-f]+$/.test(hex)) return null;
  const stripped = hex.replace(/^0+/, "");
  return stripped === "" ? "0" : stripped;
}

/**
 * Parses the published document.
 *
 * Strict on purpose: an entry that is not `{status: "REVOKED"|"SUSPENDED"}` means the
 * document is not the one this module understands, and a list it does not understand
 * cannot be used to clear a certificate.
 *
 * @param {unknown} document
 * @returns {{ok: true, entries: Set<string>} | {ok: false, reason: string}}
 */
export function parseRevocationList(document) {
  if (!document || typeof document !== "object") {
    return { ok: false, reason: "not_an_object" };
  }
  const entries = /** @type {Record<string, unknown>} */ (
    /** @type {{entries?: unknown}} */ (document).entries
  );
  if (!entries || typeof entries !== "object" || Array.isArray(entries)) {
    return { ok: false, reason: "entries_missing" };
  }

  const serials = Object.keys(entries);
  if (serials.length > MAX_ENTRIES) return { ok: false, reason: "entries_too_many" };

  /** @type {Set<string>} */
  const revoked = new Set();
  for (const serial of serials) {
    const normalised = normaliseSerial(serial);
    if (normalised === null) return { ok: false, reason: "serial_malformed" };
    const entry = entries[serial];
    if (!entry || typeof entry !== "object") return { ok: false, reason: "entry_malformed" };
    const status = /** @type {{status?: unknown}} */ (entry).status;
    if (status !== "REVOKED" && status !== "SUSPENDED") {
      return { ok: false, reason: "status_unknown" };
    }
    revoked.add(normalised);
  }
  return { ok: true, entries: revoked };
}

/**
 * Reads `max-age` out of a `cache-control` header, clamped.
 *
 * @param {string | null} header
 */
export function maxAgeFromCacheControl(header) {
  const match = /(?:^|,)\s*max-age\s*=\s*(\d+)/i.exec(header ?? "");
  if (!match) return DEFAULT_MAX_AGE_MS;
  const seconds = Number(match[1]);
  if (!Number.isFinite(seconds)) return DEFAULT_MAX_AGE_MS;
  return Math.min(MAX_MAX_AGE_MS, Math.max(MIN_MAX_AGE_MS, seconds * 1000));
}

/**
 * Fetches the list once.
 *
 * @param {{
 *   url?: string,
 *   fetchImpl?: typeof fetch,
 *   now?: number,
 *   timeoutMs?: number,
 *   headers?: Record<string, string>,
 * }} options
 * @returns {Promise<RevocationSnapshot>}
 */
export async function fetchRevocationList({
  url = GOOGLE_CRL_URL,
  fetchImpl = fetch,
  now = Date.now(),
  timeoutMs = 8000,
  headers = {},
} = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const response = await fetchImpl(url, {
      headers: { accept: "application/json", ...headers },
      redirect: "error",
      signal: controller.signal,
    });
    if (!response.ok) return { ok: false, reason: `http_${response.status}` };

    const declared = Number(response.headers.get("content-length") ?? 0);
    if (Number.isFinite(declared) && declared > MAX_BYTES) {
      return { ok: false, reason: "too_large" };
    }
    const text = await response.text();
    if (Buffer.byteLength(text, "utf8") > MAX_BYTES) return { ok: false, reason: "too_large" };

    let document;
    try {
      document = JSON.parse(text);
    } catch {
      return { ok: false, reason: "not_json" };
    }
    const parsed = parseRevocationList(document);
    if (!parsed.ok) return parsed;
    return {
      ok: true,
      entries: parsed.entries,
      fetchedAt: now,
      maxAgeMs: maxAgeFromCacheControl(response.headers.get("cache-control")),
    };
  } catch (error) {
    const aborted = /** @type {{name?: string}} */ (error)?.name === "AbortError";
    return { ok: false, reason: aborted ? "timeout" : "unreachable" };
  } finally {
    clearTimeout(timer);
  }
}

/**
 * A snapshot cache with one in-flight fetch.
 *
 * @param {{
 *   url?: string,
 *   fetchImpl?: typeof fetch,
 *   now?: () => number,
 *   timeoutMs?: number,
 * }} options
 */
export function createRevocationCache({
  url = GOOGLE_CRL_URL,
  fetchImpl = fetch,
  now = () => Date.now(),
  timeoutMs = 8000,
} = {}) {
  /** @type {RevocationSnapshot | null} */
  let snapshot = null;
  /** @type {Promise<RevocationSnapshot> | null} */
  let inFlight = null;

  /**
   * The freshest snapshot this process has, fetching only when the current one expires.
   * A failed refresh keeps serving the old snapshot until it goes stale, then fails
   * closed.
   */
  async function get() {
    const at = now();
    if (snapshot?.ok && at - snapshot.fetchedAt <= snapshot.maxAgeMs) return snapshot;
    if (inFlight) return inFlight;

    inFlight = (async () => {
      const fresh = await fetchRevocationList({ url, fetchImpl, now: at, timeoutMs });
      if (fresh.ok) {
        snapshot = fresh;
        return fresh;
      }
      if (snapshot?.ok && at - snapshot.fetchedAt <= snapshot.maxAgeMs) return snapshot;
      snapshot = fresh;
      return fresh;
    })();
    try {
      return await inFlight;
    } finally {
      inFlight = null;
    }
  }

  return { get, peek: () => snapshot };
}
