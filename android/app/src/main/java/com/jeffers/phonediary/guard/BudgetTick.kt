package com.jeffers.phonediary.guard

/**
 * Scheduling policy for same-window budget checks.
 *
 * One minute is the maximum idle period, but a nearly exhausted allowance gets a
 * shorter wake-up so an existing ledger value cannot make enforcement overshoot by
 * a full minute.
 */
internal object BudgetTick {
    const val MAX_DELAY_MILLIS = 60_000L

    fun delayMillis(remainingSeconds: Int): Long {
        if (remainingSeconds <= 0) return MAX_DELAY_MILLIS
        return (remainingSeconds.toLong() * 1_000L)
            .coerceAtMost(MAX_DELAY_MILLIS)
            .coerceAtLeast(1L)
    }
}
