/**
 * Whether the portal's mailer is working, remembered from the last attempt.
 *
 * Supabase does not expose its SMTP state, so the only honest probe is a real attempt:
 * `signInWithOtp` answers `429 over_email_send_rate_limit` when the built-in mailer is
 * exhausted or unconfigured. This module remembers that failure so the sign-in page can
 * stop offering a form that cannot work, and re-offers it after a success.
 *
 * In memory on purpose: a restart forgets, which errs towards showing the form again
 * rather than hiding it forever behind a stale verdict.
 */

/** Six hours: long enough to stop a parent retrying all evening, short enough to recover. */
export const BROKEN_FOR_MS = 6 * 60 * 60 * 1000;

let lastFailureAt = 0;

/** @param {number} [now] */
export function recordMailFailure(now = Date.now()) {
  lastFailureAt = now;
}

/** A success means the mailer works again, whatever happened before. */
export function recordMailSuccess() {
  lastFailureAt = 0;
}

/** @param {number} [now] */
export function mailLooksBroken(now = Date.now()) {
  if (!lastFailureAt) return false;
  return now - lastFailureAt < BROKEN_FOR_MS;
}

/** Test seam: the module is process-wide. */
export function resetMailHealth() {
  lastFailureAt = 0;
}
