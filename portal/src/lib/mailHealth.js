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

/** @type {Map<string, number>} */
const failures = new Map();

function keyFor(scope) {
  return String(scope ?? "global").trim().toLowerCase() || "global";
}

/** @param {number} [now] @param {string} [scope] */
export function recordMailFailure(now = Date.now(), scope = "global") {
  failures.set(keyFor(scope), now);
}

/** A success means this normalized sender scope works again. */
export function recordMailSuccess(scope = "global") {
  failures.delete(keyFor(scope));
}

/** @param {number} [now] @param {string} [scope] */
export function mailLooksBroken(now = Date.now(), scope = "global") {
  const lastFailureAt = failures.get(keyFor(scope));
  if (!lastFailureAt) return false;
  if (now - lastFailureAt >= BROKEN_FOR_MS) {
    failures.delete(keyFor(scope));
    return false;
  }
  return true;
}

/** Test seam: the module is process-wide. */
export function resetMailHealth() {
  failures.clear();
}
