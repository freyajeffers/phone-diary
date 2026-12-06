// @ts-check

import { validateEndpoint } from "../_shared/deliver.js";

/**
 * @typedef {{ok: boolean, status: number, detail: string}} Delivery
 * @typedef {{status?: string} | null} PersistedOutcome
 * @typedef {{device_id: string, status: number, detail: string, disabled: boolean}} PushError
 * @typedef {{sent: number, failed: number, persistenceFailed: number, error: PushError | null}} PushClassification
 */

/**
 * Decide whether a stored endpoint may be contacted at all, before notify-push
 * asks for a delivery.
 *
 * deliverWake() already validates before it encrypts, so this is not the only
 * guard — it is the one that lets the *job* see the refusal. An endpoint that
 * fails the SSRF policy is a failed attempt like any other: it is counted,
 * its outcome is recorded (so a row that keeps failing is eventually disabled),
 * and no key material is loaded, no ECDH is run, and no request is built.
 *
 * @param {string} endpoint
 * @returns {{ok: boolean, detail: string}}
 */
export function preflightTarget(endpoint) {
  try {
    validateEndpoint(endpoint);
    return { ok: true, detail: "" };
  } catch (err) {
    return { ok: false, detail: String(err).slice(0, 160) };
  }
}

/**
 * Classifies one delivery only after its outcome has been persisted.
 *
 * A successful distributor request without a recorded outcome is not a successful
 * job: the next invocation cannot know that the attempt happened, so it must be
 * surfaced as a retryable persistence failure rather than counted as sent.
 *
 * @param {{deviceId: string, delivery: Delivery, outcome: PersistedOutcome, outcomeError: unknown}} input
 * @returns {PushClassification}
 */
export function classifyPushOutcome({ deviceId, delivery, outcome, outcomeError }) {
  if (outcomeError) {
    return {
      sent: 0,
      failed: 0,
      persistenceFailed: 1,
      error: {
        device_id: deviceId,
        status: 0,
        detail: "outcome_persistence_failed",
        disabled: false,
      },
    };
  }

  if (delivery.ok) {
    return { sent: 1, failed: 0, persistenceFailed: 0, error: null };
  }

  return {
    sent: 0,
    failed: 1,
    persistenceFailed: 0,
    error: {
      device_id: deviceId,
      status: delivery.status,
      detail: delivery.detail,
      disabled: outcome?.status === "disabled",
    },
  };
}
