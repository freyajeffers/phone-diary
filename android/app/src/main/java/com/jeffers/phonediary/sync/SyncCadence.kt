package com.jeffers.phonediary.sync

/**
 * When periodic sync is re-armed.
 *
 * The interval is the policy's (`rules.capture.sync_minutes`), and the policy is only
 * learned inside a pass: the periodic request stayed whatever the app scheduled at first
 * launch or at pairing. A parent who moved the phone from every four hours to every fifteen
 * minutes therefore waited out the old interval, and on the parent's page a phone that
 * reports four-hourly is indistinguishable from one that has stopped.
 *
 * The cadence is read from the store before and after the apply rather than judged from the
 * verdict, because the two do not line up: an apply that is rejected — a bad signature, a
 * changed signing key, a Device Owner hardening failure — stores nothing and must not
 * reschedule, while an apply that stores the policy and then fails to acknowledge it has
 * changed the phone's cadence and must.
 */
internal object SyncCadence {
    /** Whether [after] asks for a different interval from [before]. */
    fun changed(
        before: Long,
        after: Long,
    ): Boolean = before != after

    /**
     * Runs [apply] and calls [reschedule] when the stored cadence changed under it.
     *
     * The reschedule is best-effort and silent: WorkManager refusing the request, or the
     * store becoming unreadable at that moment, must not fail a pass whose upload and policy
     * already succeeded. The next apply re-arms, and so does every app launch.
     */
    fun <T> applyAndReschedule(
        readMinutes: () -> Long,
        reschedule: () -> Unit,
        apply: () -> T,
    ): T {
        val before = readMinutes()
        try {
            return apply()
        } finally {
            runCatching {
                if (changed(before, readMinutes())) reschedule()
            }
        }
    }
}
