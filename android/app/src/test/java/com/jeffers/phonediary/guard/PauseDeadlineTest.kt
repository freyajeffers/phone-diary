package com.jeffers.phonediary.guard

import com.jeffers.phonediary.security.TrustedClock
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A pause is stored as both a wall deadline (what a parent asked for) and an
 * elapsed deadline (what the phone can actually measure). These pin the rule
 * that decides which one wins — before any SharedPreferences are involved.
 */
class PauseDeadlineTest {
    private fun clock(
        elapsed: Long,
        wall: Long,
        boot: Long = 1L,
        anchored: Boolean = true,
    ) = TrustedClock(
        elapsed = { elapsed },
        wall = { wall },
        boot = { boot },
        anchorElapsed = if (anchored) 1_000L else null,
        anchorWall = if (anchored) 10_000L else null,
        anchorBoot = if (anchored) 1L else null,
    )

    private val deadline =
        PauseDeadline(untilWall = 1_060_000L, untilElapsed = 61_000L, boot = 1L)

    @Test
    fun `moving the clock forward cannot end a pause`() {
        // Only 1s of real time passed; the claimed wall time is past the deadline.
        assertTrue(deadline.active(clock(elapsed = 2_000L, wall = 9_999_999L)))
    }

    @Test
    fun `moving the clock back cannot extend a pause`() {
        assertTrue(deadline.active(clock(elapsed = 2_000L, wall = 0L)))
    }

    @Test
    fun `the pause ends when measured time reaches the deadline`() {
        assertFalse(deadline.active(clock(elapsed = 61_000L, wall = 1_060_000L)))
    }

    @Test
    fun `a pause from an earlier boot falls back to its wall deadline`() {
        val old = PauseDeadline(untilWall = 1_060_000L, untilElapsed = 61_000L, boot = 0L)
        assertFalse(old.active(clock(elapsed = 2_000L, wall = 1_070_000L)))
        assertTrue(old.active(clock(elapsed = 2_000L, wall = 1_050_000L)))
    }

    @Test
    fun `an unanchored clock cannot pretend the elapsed deadline is trustworthy`() {
        assertFalse(
            deadline.active(clock(elapsed = 2_000L, wall = 1_070_000L, anchored = false)),
        )
    }
}
