package com.jeffers.phonediary.guard

/**
 * How much time a child may spend in one app today.
 *
 * Two ways a parent can extend it, and they must not be confused. The daily limit is a
 * standing allowance; a granted request is a one-off *"you may have fifteen more minutes,
 * starting now"*. Adding those minutes to the daily limit alone is wrong in the case that
 * matters most: a child asks when they have just been blocked, which is to say when
 * today's usage already exceeds the limit. Fourteen minutes of allowance added to a day
 * forty minutes over changes nothing, the block screen returns immediately, and both
 * people conclude the app is broken — which is exactly what happened on the handset.
 *
 * So a grant also records a floor: the usage at the moment of the grant plus the granted
 * minutes. The effective budget is whichever is larger. A child who is inside their
 * allowance simply gets the extra minutes on top of the day; a child who is over gets the
 * minutes they were promised, measured from when the promise was made.
 */
object Allowance {
    /** Budget for today, in seconds, given the limit, today's granted minutes, and any floor. */
    fun effectiveBudgetSeconds(
        limitSeconds: Int,
        bonusMinutes: Int,
        floorSeconds: Int,
    ): Int {
        val extended = limitSeconds + bonusMinutes.coerceAtLeast(0) * 60
        return maxOf(extended, floorSeconds)
    }

    /**
     * The usage a grant has to reach before it is spent.
     *
     * `usedSeconds` is usage today at the moment of the grant, so the child receives the
     * full granted time from now rather than a top-up to an allowance already exhausted.
     */
    fun floorForGrant(
        usedSeconds: Int,
        minutes: Int,
    ): Int = usedSeconds.coerceAtLeast(0) + minutes.coerceAtLeast(0) * 60
}
