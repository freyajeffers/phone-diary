package com.jeffers.phonediary.data

import android.content.Context

/**
 * Apps the family asked us not to record.
 *
 * The server already drops events from blocked apps, but that happens after the
 * text has left the phone. A block is a promise about what is recorded, so it is
 * applied at capture time first and treated as the only line of defence on the
 * device — the server's copy is a second one, not the first.
 *
 * Stored as a comma-separated list in SharedPreferences by the sync worker, which
 * refreshes it from `rpc_my_capture_policy_v1` on every cycle.
 */
class CaptureBlocklist(
    context: Context,
) {
    private val prefs =
        context.applicationContext
            .getSharedPreferences("capture", Context.MODE_PRIVATE)

    /** Parsed once per call: the list changes only when a sync completes. */
    fun blocked(): Set<String> = parseBlocked(prefs.getString("blocked", "").orEmpty())

    fun isBlocked(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName in blocked()
    }

    /**
     * The sync worker stores this as a string (it arrives from JSON), so reading it
     * with getInt would throw ClassCastException the first time it was set — a crash
     * on the exact path that matters. Both shapes are accepted.
     */
    fun retentionDays(): Int = retentionFrom(prefs.all["retention_days"])

    companion object {
        /**
         * Reads retention however it was stored. The sync worker writes an Int; the
         * onboarding screen used to call getString directly and crashed with
         * `ClassCastException: Integer cannot be cast to String` on launch, on the
         * very screen a parent sees during setup. Pure so both shapes are testable
         * without an Android runtime.
         */
        fun retentionFrom(raw: Any?): Int {
            val days =
                when (raw) {
                    is Int -> raw
                    is Long -> raw.toInt()
                    is String -> raw.trim().toIntOrNull()
                    else -> null
                } ?: 7
            return days.coerceIn(1, 90)
        }

        /** Tolerates spaces, blanks, and duplicates: this list is written by us. */
        fun parseBlocked(raw: String): Set<String> =
            raw
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
    }
}
