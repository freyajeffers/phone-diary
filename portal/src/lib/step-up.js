// @ts-check
/**
 * Step-up: a short-lived proof that the person at the keyboard re-asserted a hardware
 * credential just now, on this browser.
 *
 * Two things in this portal should not be doable on the strength of a magic link alone,
 * because a mailbox is the weakest credential in the system:
 *
 *   - adding a **passkey** to the account, in a household that has latched into split
 *     custody. A mailbox that is compromised for five minutes must not be enough to enrol a
 *     credential that outlives the mailbox. (`R6-04`.)
 *   - (later, when the custody ceremony lands) any operation that spends `K_parent`.
 *
 * So the ticket is a sealed cookie, `SameSite=Strict`, `HttpOnly`, five minutes, and bound
 * to the account and to this deploy's cookie jar. `Strict` rather than `Lax` because nothing
 * ever needs to arrive here from another site: the assertion is posted by this page, and a
 * cross-site navigation arriving with a step-up ticket is exactly what we do not want.
 *
 * The ticket is *not* a session. It authorises one narrow action for a few minutes and is
 * useless on its own; the routes that accept it still require the ordinary session cookie.
 */

import { authCookieName, cookieKey } from "../env.js";
import { openPayload, sealPayload } from "./session-seal.js";

/** Five minutes: long enough to open the browser's passkey prompt, short enough to forget. */
export const STEP_UP_TTL_SECONDS = 300;

/** Freshness window for a GoTrue WebAuthn `amr` claim on a step-up assertion. */
export const STEP_UP_AMR_FRESHNESS_SECONDS = 60;
/** Small clock-skew allowance for GoTrue `amr[].timestamp` slightly ahead of this server. */
export const STEP_UP_AMR_CLOCK_SKEW_SECONDS = 10;

export const STEP_UP_COOKIE = authCookieName("pd_stepup");

export const STEP_UP_COOKIE_ATTRIBUTES = Object.freeze({
  httpOnly: true,
  sameSite: "Strict",
  path: "/",
  maxAge: STEP_UP_TTL_SECONDS,
});

const AAD = `stepup|${STEP_UP_COOKIE}`;

/** Short-lived sealed cookie binding a server-proxied WebAuthn step-up challenge to `session.user_id`. */
export const STEP_UP_CHALLENGE_TTL_SECONDS = 300;
export const STEP_UP_CHALLENGE_COOKIE = authCookieName("pd_stepup_challenge");
export const STEP_UP_CHALLENGE_COOKIE_ATTRIBUTES = Object.freeze({
  httpOnly: true,
  sameSite: "Strict",
  path: "/",
  maxAge: STEP_UP_CHALLENGE_TTL_SECONDS,
});
const CHALLENGE_AAD = `stepupchallenge|${STEP_UP_CHALLENGE_COOKIE}`;

/**
 * @param {{userId: string, challengeId: string}} challenge
 * @param {number} [now]
 */
export function sealStepUpChallenge(challenge, now = Date.now()) {
  return sealPayload(
    {
      userId: String(challenge.userId ?? ""),
      challengeId: String(challenge.challengeId ?? ""),
      at: Math.floor(now / 1000),
    },
    cookieKey("stepupchallenge"),
    CHALLENGE_AAD,
  );
}

/**
 * Opens a sealed step-up challenge cookie, or returns null.
 *
 * @param {string} value
 * @param {{userId: string, now?: number}} expected
 * @returns {{userId: string, challengeId: string, at: number}|null}
 */
export function openStepUpChallenge(value, { userId, now = Date.now() }) {
  const challenge = openPayload(value, cookieKey("stepupchallenge"), CHALLENGE_AAD);
  if (
    !challenge ||
    typeof challenge.userId !== "string" ||
    typeof challenge.challengeId !== "string" ||
    !challenge.challengeId ||
    typeof challenge.at !== "number"
  ) {
    return null;
  }
  if (!userId || challenge.userId !== userId) return null;
  const age = Math.floor(now / 1000) - challenge.at;
  if (!Number.isFinite(age) || age > STEP_UP_CHALLENGE_TTL_SECONDS || age < -60) return null;
  return challenge;
}

/**
 * Verifies that a GoTrue JWT payload (or `amr` array) contains a fresh WebAuthn entry.
 *
 * Fails closed whenever `amr` is missing, malformed, contains only non-passkey methods
 * (`otp`, `magiclink`, `oauth`, `password`), or has a stale/excessively-future timestamp.
 *
 * @param {unknown} claimsOrAmr
 * @param {number} [now]
 * @returns {boolean}
 */
export function hasFreshWebAuthnAmr(claimsOrAmr, now = Date.now()) {
  const amr = Array.isArray(claimsOrAmr)
    ? claimsOrAmr
    : claimsOrAmr && typeof claimsOrAmr === "object" && Array.isArray(/** @type {any} */ (claimsOrAmr).amr)
      ? /** @type {any} */ (claimsOrAmr).amr
      : null;
  if (!amr || amr.length === 0) return false;

  const nowSec = Math.floor(now / 1000);
  for (const entry of amr) {
    if (!entry || typeof entry !== "object") continue;
    if (String(entry.method ?? "").toLowerCase() !== "webauthn") continue;
    const ts = Number(entry.timestamp);
    if (!Number.isFinite(ts) || ts <= 0) continue;
    const age = nowSec - ts;
    if (age <= STEP_UP_AMR_FRESHNESS_SECONDS && age >= -STEP_UP_AMR_CLOCK_SKEW_SECONDS) {
      return true;
    }
  }
  return false;
}

/**
 * @param {{userId: string, method: string}} ticket
 * @param {number} [now]
 */
export function sealStepUp(ticket, now = Date.now()) {
  return sealPayload(
    { userId: String(ticket.userId ?? ""), method: String(ticket.method ?? ""), at: Math.floor(now / 1000) },
    cookieKey("stepup"),
    AAD,
  );
}

/**
 * Opens a step-up ticket, or answers null.
 *
 * Null covers "no cookie", "someone else's ticket", "tampered", "older than five minutes" and
 * "not a ticket at all". A caller has one question — may this action proceed — and every one
 * of those answers it the same way.
 *
 * @param {string} value
 * @param {{userId: string, now?: number}} expected
 * @returns {{userId: string, method: string, at: number}|null}
 */
export function openStepUp(value, { userId, now = Date.now() }) {
  const ticket = openPayload(value, cookieKey("stepup"), AAD);
  if (!ticket || typeof ticket.userId !== "string" || typeof ticket.at !== "number") return null;
  // A ticket minted for another account is not a step-up for this one, even though only this
  // deployment could have sealed it.
  if (!userId || ticket.userId !== userId) return null;
  if (Math.floor(now / 1000) - ticket.at > STEP_UP_TTL_SECONDS) return null;
  if (Math.floor(now / 1000) - ticket.at < -60) return null;
  return ticket;
}

/**
 * Whether passkey enrolment may proceed.
 *
 * The whole decision, as a pure function, so the rule can be read and tested without a
 * database, a cookie jar or a browser. `latched` is the household's one-way split-custody
 * flag (`rpc_account_custody_v1`), `stepUpAt` the moment of the last accepted re-assertion
 * (from the sealed ticket), `recoveryAuthorized` whether an approved, unexpired co-signed
 * `enrol_passkey` authorization exists for this user, and `now` a clock a test can move.
 *
 * Three rules, and none of them is decoration:
 *
 *   1. An unlatched household enrols a passkey from a signed-in session, as it always has.
 *      Requiring a second factor before there is one would make the first passkey
 *      impossible to add.
 *   2. A latched household needs a fresh passkey re-assertion that is still inside the
 *      window.
 *   3. If a latched account has no passkeys (or lost them), a co-signed single-use
 *      `enrol_passkey` authorization (`recoveryAuthorized: true`) unlocks exactly one
 *      passkey enrolment without falling back to mailbox access.
 *
 * @param {{latched: boolean, stepUpAt?: number|null, recoveryAuthorized?: boolean, now?: number}} input
 * @returns {{allowed: boolean, reason: "open"|"unlatched"|"recovery-authorized"|"step-up-required"|"step-up-expired"}}
 */
export function passkeyEnrolmentDecision({
  latched,
  stepUpAt = null,
  recoveryAuthorized = false,
  now = Date.now(),
}) {
  if (!latched) return { allowed: true, reason: "unlatched" };
  if (stepUpAt) {
    const age = Math.floor(now / 1000) - Number(stepUpAt);
    if (Number.isFinite(age) && age >= 0 && age <= STEP_UP_TTL_SECONDS) {
      return { allowed: true, reason: "open" };
    }
  }
  if (recoveryAuthorized) return { allowed: true, reason: "recovery-authorized" };
  return { allowed: false, reason: "step-up-required" };
}
