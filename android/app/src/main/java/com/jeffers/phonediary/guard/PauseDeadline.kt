package com.jeffers.phonediary.guard

import com.jeffers.phonediary.security.TrustedClock

/**
 * The two deadlines a pause carries, and the boot they were measured in.
 *
 * Wall time is what a parent asked for ("until 10:30"); elapsed time is what the
 * phone can measure without trusting its own clock. Which one decides is not a
 * policy decision — [TrustedClock] already knows whether the elapsed measurement
 * is anchored to this boot — so this type only holds the facts and asks.
 */
data class PauseDeadline(
    val untilWall: Long,
    val untilElapsed: Long,
    val boot: Long,
) {
    fun active(clock: TrustedClock): Boolean =
        clock.pauseActive(
            untilElapsed = untilElapsed,
            untilWall = untilWall,
            savedBoot = boot,
        )
}
