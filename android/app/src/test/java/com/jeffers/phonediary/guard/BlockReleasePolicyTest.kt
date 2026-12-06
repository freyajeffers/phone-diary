package com.jeffers.phonediary.guard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The block screen and the guard have to answer the same question the same way.
 *
 * A policy rule's `daily_budget_seconds` is seconds. The screen once read it as minutes and
 * multiplied by sixty, so a sixty-second limit behaved like an hour: the screen dismissed
 * itself after a minute of use while the guard still had the app suspended — the child saw
 * the app close again with no explanation. These cases pin the unit, not the arithmetic.
 */
class BlockReleasePolicyTest {
    @Test
    fun `a sixty second limit still blocks at sixty five seconds of use`() {
        assertTrue(
            BlockReleasePolicy.shouldRemainBlockedForLimit(
                paused = false,
                usedSeconds = 65,
                limitSeconds = 60,
                bonusMinutes = 0,
                floorSeconds = 0,
            ),
        )
    }

    @Test
    fun `usage below the limit releases the screen`() {
        assertFalse(
            BlockReleasePolicy.shouldRemainBlockedForLimit(
                paused = false,
                usedSeconds = 59,
                limitSeconds = 60,
                bonusMinutes = 0,
                floorSeconds = 0,
            ),
        )
    }

    @Test
    fun `an hour long limit is not reached by one minute of use`() {
        assertFalse(
            BlockReleasePolicy.shouldRemainBlockedForLimit(
                paused = false,
                usedSeconds = 65,
                limitSeconds = 3_600,
                bonusMinutes = 0,
                floorSeconds = 0,
            ),
        )
    }

    @Test
    fun `granted minutes extend the limit for the rest of the day`() {
        // Sixty seconds plus fifteen granted minutes is 960 seconds, not 960 minutes.
        assertFalse(
            BlockReleasePolicy.shouldRemainBlockedForLimit(
                paused = false,
                usedSeconds = 959,
                limitSeconds = 60,
                bonusMinutes = 15,
                floorSeconds = 0,
            ),
        )
        assertTrue(
            BlockReleasePolicy.shouldRemainBlockedForLimit(
                paused = false,
                usedSeconds = 960,
                limitSeconds = 60,
                bonusMinutes = 15,
                floorSeconds = 0,
            ),
        )
    }

    @Test
    fun `a grant floor outlives a limit that is already spent`() {
        // A child who asks after being blocked is promised time from the moment of the
        // grant, which is why the floor is usage-at-grant plus the granted minutes.
        assertFalse(
            BlockReleasePolicy.shouldRemainBlockedForLimit(
                paused = false,
                usedSeconds = 4_000,
                limitSeconds = 60,
                bonusMinutes = 0,
                floorSeconds = 4_000 + 900,
            ),
        )
        assertTrue(
            BlockReleasePolicy.shouldRemainBlockedForLimit(
                paused = false,
                usedSeconds = 4_900,
                limitSeconds = 60,
                bonusMinutes = 0,
                floorSeconds = 4_900,
            ),
        )
    }

    @Test
    fun `a pause blocks regardless of how little has been used`() {
        assertTrue(
            BlockReleasePolicy.shouldRemainBlockedForLimit(
                paused = true,
                usedSeconds = 0,
                limitSeconds = 60,
                bonusMinutes = 0,
                floorSeconds = 0,
            ),
        )
    }
}
