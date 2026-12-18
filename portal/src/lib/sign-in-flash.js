/**
 * The whole vocabulary the sign-in page is allowed to speak.
 *
 * `?notice=` and `?error=` both arrive in a URL, and a URL is attacker territory. The
 * page used to fall back to the raw key it was handed (`NOTICES[raw] ?? raw`), so a link
 * someone else wrote could put a sentence of their choosing on the portal's sign-in page
 * — a convincing "your session was ended, sign in again here" is a phishing page that
 * lives on the real domain. The same door carried the provider's own error text, which
 * names its internals and reads like a stack trace to a parent.
 *
 * So: keys in, sentences out, and an unknown key says nothing at all. A redirect that
 * wants to say something has to add a key here first, in one place, where the sentence
 * can be read and checked.
 */

/** @typedef {{notice: string, error: string}} SignInFlash */

/** @type {Record<string, string>} */
export const NOTICES = {
  "session-elsewhere":
    "That sign-in was for a different Phone Diary installation, so it was cleared. Sign in again here.",
  "signed-out": "You are signed out in this browser. The phone is still recording.",
  "signed-out-everywhere":
    "You are signed out everywhere, in every browser and on every device. The phone is still recording.",
};

/**
 * A session the server ended leaves its reason in a two-minute cookie rather than in the
 * URL — the sentence belongs to the reason, and a reason is not something a link can
 * choose. An unrecognised reason says nothing, for the same reason an unrecognised key
 * does.
 *
 * @type {Record<string, string>}
 */
export const SIGNED_OUT = {
  revoked: "You were signed out because that session was ended — possibly from another device.",
  idle: "You were signed out after a while without use, to keep the portal safe on a shared device.",
  expired: "That sign-in had been open long enough; sign in again.",
  not_yours: "That sign-in did not belong to this account.",
  unknown: "That sign-in is no longer valid; sign in again.",
};

/**
 * Keys produced by `callbackErrorKey()` in `magic-link.js`. Each sentence says what
 * happened and what still works, and none of them repeats the provider's wording.
 *
 * @type {Record<string, string>}
 */
export const ERRORS = {
  "link-expired":
    "That sign-in link has expired. Links work once and only for a short time — ask for a new one.",
  "link-used": "That sign-in link was already used. Ask for a new one.",
  "link-invalid": "That sign-in link is not valid for this portal. Ask for a new one.",
  cancelled: "That sign-in was cancelled, so nothing changed. Sign in when you are ready.",
  "state-mismatch":
    "That sign-in did not finish in the browser that started it. Start again from this browser.",
  "rate-limited":
    "Too many sign-in attempts in a short time. Wait a few minutes, or use Continue with Google.",
  "sign-in-failed": "Signing in did not complete. Try again, or use Continue with Google.",
  "sign-out-degraded":
    "This browser was signed out locally, but the server could not confirm every remote session was ended. Sign in again and retry.",
  // Every form carries a double-submit token; a tab left open outlives it, and the
  // route sends the parent back here rather than to a 400 page they would re-post.
  session: "That form expired before it was sent. Nothing changed — try again.",
};

/**
 * Resolves the query keys into the two sentences the page may show.
 *
 * A session-ended reason outranks a `?notice=`: the cookie is written by the server that
 * ended the session and a URL cannot mint one.
 *
 * @param {{notice?: string, error?: string, signedOut?: string}} [input]
 * @returns {SignInFlash}
 */
export function signInFlash({ notice = "", error = "", signedOut = "" } = {}) {
  const noticeKey = String(notice ?? "");
  const errorKey = String(error ?? "");
  const ended = String(signedOut ?? "");
  return {
    // hasOwn, not a truthiness test: "constructor" and "__proto__" are strings anyone can
    // put in a URL, and an object literal answers for both of them.
    notice: own(SIGNED_OUT, ended) || own(NOTICES, noticeKey) || "",
    error: own(ERRORS, errorKey) || "",
  };
}

/**
 * The map's own sentence for a key, or "" — never an inherited property.
 *
 * @param {Record<string, string>} map
 * @param {string} key
 */
function own(map, key) {
  return key && Object.hasOwn(map, key) ? map[key] : "";
}
