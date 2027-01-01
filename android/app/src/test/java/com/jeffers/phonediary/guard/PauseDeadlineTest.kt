package com.jeffers.phonediary.guard

import com.jeffers.phonediary.security.TrustedClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

/**
 * A pause is stored as both a wall deadline (what a parent asked for) and an elapsed deadline (what
 * the phone can actually measure). These pin the rule that decides which one wins — before any
 * SharedPreferences are involved — and the clock time the block screen shows for the end.
 */
class PauseDeadlineTest {
    private fun clock(
        elapsed: Long,
        wall: Long,
        boot: Long = 1L,
        anchor: TrustedClock.Anchor? =
            TrustedClock.Anchor(
                trustedWall = 10_000L,
                localWall = 10_000L,
                elapsed = 1_000L,
                boot = 1L,
                vouched = true,
            ),
    ) = TrustedClock(
        elapsed = { elapsed },
        wall = { wall },
        boot = { boot },
        anchor = anchor,
    )

    private val deadline =
        PauseDeadline(untilWall = 1_060_000L, untilElapsed = 61_000L, boot = 1L)

    private val pacific = ZoneId.of("America/Los_Angeles")

    /** 2026-12-06 15:15 in Pacific — the end time a child would read off the phone. */
    private val pauseEndsAtMillis = 1796598900000L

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
    fun `an unanchored clock still measures this boot's pause monotonically`() {
        // This test used to assert the opposite, and that expectation was the hole R12-CR-09 names:
        // without an anchor the pause fell back to the wall clock, so a child who moved it forward
        // ended a pause the monotonic clock was still measuring. An anchor answers "can wall time be
        // trusted"; comparing two readings from one boot's monotonic clock needs no anchor at all.
        // The wall clock below says the pause is over, and the elapsed one says it is not.
        assertTrue(deadline.active(clock(elapsed = 2_000L, wall = 1_070_000L, anchor = null)))
        assertFalse(
            "and the deadline still ends it",
            deadline.active(clock(elapsed = 61_000L, wall = 1L, anchor = null)),
        )
    }

    @Test
    fun `the end time is the parent's hour in the phone's timezone`() {
        val pause = PauseDeadline(untilWall = pauseEndsAtMillis, untilElapsed = 0L, boot = 1L)

        assertEquals("3:15 PM", pause.endText(zone = pacific, locale = Locale.US))
        // The same instant is a different hour on a phone set to UTC, which is why the screen
        // formats in the device's zone rather than the server's.
        assertEquals("11:15 PM", pause.endText(zone = ZoneId.of("UTC"), locale = Locale.US))
    }

    @Test
    fun `a 24-hour locale reads the same instant without AM or PM`() {
        val pause = PauseDeadline(untilWall = pauseEndsAtMillis, untilElapsed = 0L, boot = 1L)

        assertEquals("23:15", pause.endText(zone = ZoneId.of("UTC"), locale = Locale.GERMANY))
    }

    @Test
    fun `the block screen's deadline extra formats exactly like the deadline itself`() {
        val pause = PauseDeadline(untilWall = pauseEndsAtMillis, untilElapsed = 0L, boot = 1L)

        assertEquals(
            pause.endText(zone = pacific, locale = Locale.US),
            PauseDeadline.endTimeText(pauseEndsAtMillis, pacific, Locale.US),
        )
    }
}
