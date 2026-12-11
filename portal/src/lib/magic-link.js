/**
 * The sign-in types this portal will spend a token for.
 *
 * The `type` travels in the email link's query string, which means it is caller-supplied
 * text handed to the provider. GoTrue would answer an unknown type with its own error,
 * but "ask the provider first" is one outbound request per junk link, so the set is
 * stated here and anything outside it is refused before a connection is opened. The
 * portal only ever mints `magiclink`; the rest are the other links GoTrue can send for an
 * address it already knows.
 */
const MAGIC_LINK_TYPES = new Set(["magiclink", "email", "recovery", "invite"]);

/**
 * The `type` a link claims, folded, or `""` when it names something this portal does not
 * accept. An absent type is the magic link, because that is what an older template's
 * link looks like and what the provider defaults to.
 *
 * @param {unknown} value
 * @returns {string}
 */
export function magicLinkType(value) {
  const type = String(value ?? "").trim().toLowerCase();
  if (!type) return "magiclink";
  return MAGIC_LINK_TYPES.has(type) ? type : "";
}

/**
 * The shape of a token hash, before it is sent anywhere.
 *
 * A GoTrue token hash is a hex digest. Checking the shape first is what keeps a junk
 * `?token_hash=` out of an outbound request, and it means the refusal is this portal's
 * sentence rather than whatever the provider decided to say about it.
 *
 * @param {unknown} value
 * @returns {boolean}
 */
export function magicLinkTokenShape(value) {
  return /^[A-Za-z0-9_-]{16,256}$/.test(String(value ?? ""));
}

/**
 * What to tell a parent when the provider refuses to send a sign-in link.
 *
 * Three outcomes, and they are not interchangeable: a rate limit is temporary and has an
 * alternative route, a malformed address is the parent's typo, and anything else is the
 * portal's problem. Reporting all three as 502 (the first attempt did) turns a typo into
 * "the site is down".
 *
 * @param {string|null|undefined} error message from the provider
 * @returns {{status: number, message: string}}
 */
export function magicLinkFailure(error) {
  const text = String(error ?? "");

  // GoTrue reports this three ways depending on the layer: a message ("email rate limit
  // exceeded"), an HTTP status ("429"), and its own code (`over_email_send_rate_limit`,
  // which supabase-js surfaces as error.code). Matching only the first two let the code
  // reach the page as "Could not send the link: over_email_send_rate_limit".
  if (/rate limit|too many|429|over_email_send_rate_limit|email_send_rate_limit/i.test(text)) {
    return {
      status: 429,
      message:
        "The portal cannot send sign-in email at the moment: its mail service is not set " +
        "up yet, or it has hit its hourly limit. Use Continue with Google — it signs you " +
        "in without sending anything. The owner can turn email sign-in on once the mail " +
        "service is configured.",
    };
  }

  if (/invalid|not a valid|malformed/i.test(text)) {
    return {
      status: 400,
      message: "That email address was not accepted. Check it for a typo, or use Continue with Google.",
    };
  }

  // The provider's own text never reaches the page. It used to end up here verbatim
  // (`Could not send the link: ${text}`), which put things like
  // "AuthApiError: invalid claim: missing sub claim" in front of a parent, and anything
  // the provider chose to include — a URL, a project ref — along with it. The detail is
  // logged by the caller; the page gets a sentence that names the route which still works.
  return {
    status: 502,
    message:
      "Could not send the link. The portal's mail service did not answer, so nothing was sent — " +
      "use Continue with Google, which signs you in without email. The owner can check the " +
      "mail settings.",
  };
}

/**
 * The sign-in page's key for a callback that failed, or "" when there is nothing to say.
 *
 * A callback failure arrives as the provider's `error_description` — a sentence written
 * for developers ("Email link is invalid or has expired", "invalid request: both auth
 * code and code verifier should be non-empty") — and `/auth/callback` used to forward it
 * into `/sign-in?error=` verbatim. The page then printed it. This maps every flavour onto
 * one of the keys in `sign-in-flash.js`, so the page can only say a sentence we wrote.
 *
 * Order matters: an expired link is also "invalid", and "expired" is the more useful
 * thing to tell someone; a PKCE mismatch is also an "invalid request", and telling a
 * parent to start again from this browser is the instruction that fixes it.
 *
 * @param {string|null|undefined} error
 * @returns {string} one of the keys of `ERRORS`, or "" for an empty error
 */
export function callbackErrorKey(error) {
  const text = String(error ?? "").toLowerCase();
  if (!text) return "";
  if (/expir/.test(text)) return "link-expired";
  // Word boundaries: "connection refused" contains "used" and is not a spent link.
  if (/\balready\b|\bused\b|\bconsumed\b/.test(text)) return "link-used";
  if (/denied|cancel/.test(text)) return "cancelled";
  if (/state|nonce|pkce|code.?verifier/.test(text)) return "state-mismatch";
  if (/rate.?limit|too many|429/.test(text)) return "rate-limited";
  if (/invalid|malformed|not valid|unsupported|missing|unsupported_grant/.test(text)) {
    return "link-invalid";
  }
  return "sign-in-failed";
}
