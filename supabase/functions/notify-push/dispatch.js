// @ts-check

/**
 * @typedef {{ok: boolean, status: number, detail: string}} Delivery
 * @typedef {{status?: string} | null} PersistedOutcome
 * @typedef {{device_id: string, status: number, detail: string, disabled: boolean}} PushError
 * @typedef {{sent: number, failed: number, persistenceFailed: number, error: PushError | null}} PushClassification
 */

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
