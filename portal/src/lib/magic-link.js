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

  return { status: 502, message: `Could not send the link: ${text}` };
}
