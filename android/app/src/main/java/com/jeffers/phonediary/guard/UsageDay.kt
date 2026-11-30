package com.jeffers.phonediary.guard

/**
 * Which day a usage sample belongs to.
 *
 * The calendar is only a hint. A child can move it, so a reported date is
 * accepted only when it is later than the stored one *and* enough real time
 * has passed to make a new day plausible. Anything else keeps counting the
 * current day, which means a clock jump cannot erase time already used.
 *
 * Pure so it can be tested without Android; the ledger supplies both clocks.
 */
internal object UsageDay {
    /** A day change inside six real hours is a clock change, not a new day. */
    const val MIN_REAL_MS_BEFORE_ROLLOVER: Long = 6L * 60 * 60 * 1000

    data class Stored(
        val date: String,
        val elapsedAtStart: Long,
    )

    fun resolve(
        reported: String,
        stored: Stored?,
        elapsedNow: Long,
    ): String {
        val current = stored ?: return reported
        // Backwards or equal: never re-open an older day's bucket.
        if (reported <= current.date) return current.date
        // Monotonic time went backwards (boot or anomaly): not evidence of a
        // new day either.
        if (elapsedNow < current.elapsedAtStart) return current.date
        if (elapsedNow - current.elapsedAtStart < MIN_REAL_MS_BEFORE_ROLLOVER) return current.date
        return reported
    }
}
