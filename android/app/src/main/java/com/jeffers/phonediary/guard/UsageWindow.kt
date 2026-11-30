package com.jeffers.phonediary.guard

/**
 * Monotonic foreground interval accounting for one package.
 *
 * Enforcement runs periodically, so accounting must retain the sub-second remainder
 * between ticks. The total duration remains independent from incremental accrual so the
 * eventual APP_FOREGROUND_ENDED event describes the whole interval, not its last tick.
 */
internal class UsageWindow(
    val packageName: String,
    private val startedAtElapsedMillis: Long,
) {
    private var accruedThroughElapsedMillis = startedAtElapsedMillis

    fun accrueWholeSeconds(nowElapsedMillis: Long): Int {
        if (nowElapsedMillis < accruedThroughElapsedMillis) {
            accruedThroughElapsedMillis = nowElapsedMillis
            return 0
        }

        val wholeSeconds =
            ((nowElapsedMillis - accruedThroughElapsedMillis) / MILLIS_PER_SECOND)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        accruedThroughElapsedMillis += wholeSeconds.toLong() * MILLIS_PER_SECOND
        return wholeSeconds
    }

    fun totalWholeSeconds(nowElapsedMillis: Long): Int =
        ((nowElapsedMillis - startedAtElapsedMillis).coerceAtLeast(0L) / MILLIS_PER_SECOND)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}
