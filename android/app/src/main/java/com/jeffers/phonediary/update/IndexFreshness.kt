package com.jeffers.phonediary.update

import android.content.Context

/**
 * The newest signed `entry.jar` this phone has accepted, so an older one cannot be replayed
 * (R9-UP-01).
 *
 * Replaying yesterday's index is the cheapest attack on an update channel that verifies
 * signatures: the old document is genuinely signed, its APK hashes are genuinely correct, and
 * every check passes — it just describes a world from before the release the parents are waiting
 * for. The monotonic rule is the same one the sync envelope uses for `local_seq`: time only moves
 * forward, and a step backwards is a refusal rather than a re-sync.
 */
class IndexFreshness(
    context: Context,
) {
    private val prefs =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun highestTimestamp(): Long = prefs.getLong(KEY_TIMESTAMP, 0L)

    /** `commit()`, because a rewrite the process outlives is not a remembered refusal. */
    fun record(timestamp: Long) {
        if (timestamp <= highestTimestamp()) return
        prefs.edit().putLong(KEY_TIMESTAMP, timestamp).commit()
    }

    private companion object {
        private const val PREFS = "fdroid_index_freshness"
        private const val KEY_TIMESTAMP = "highest_entry_timestamp"
    }
}
