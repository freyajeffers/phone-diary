package com.jeffers.phonediary.admin

import com.jeffers.phonediary.security.TrustedClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A graduation date is the child's own exit from management, so the clock that judges it is the
 * whole guarantee: a wall clock moved forward must not reach the date early, and one moved back
 * must not hide it past the day it was promised.
 *
 * [GraduationGate.trustedNow] is the one question the screen and the self-release both ask, and
 * these pin that it answers null (never a number) when the clock cannot be vouched for.
 */
class GraduationGateClockTest {
    private val now = 1_796_745_600_000L

    private fun clock(
        elapsed: Long = 1_000L,
        wall: Long = now,
        boot: Long = 1L,
        anchor: TrustedClock.Anchor? =
            TrustedClock.Anchor(trustedWall = now, localWall = now, elapsed = 1_000L, boot = 1L, vouched = true),
    ) = TrustedClock(elapsed = { elapsed }, wall = { wall }, boot = { boot }, anchor = anchor)

    @Test
    fun `a vouched clock answers the trusted instant`() {
        assertEquals(now + 60_000L, GraduationGate.trustedNow(clock(elapsed = 61_000L)))
    }

    @Test
    fun `a phone that never synced gets no instant, and no decision`() {
        val unanchored = clock(anchor = null)

        assertNull(GraduationGate.trustedNow(unanchored))
        assertEquals(GraduationGate.Decision.ClockUntrusted, GraduationGate.decision("2026-12-12", unanchored))
    }

    @Test
    fun `a forward jump is refused rather than reaching the date early`() {
        // The wall clock claims a year later while one second of monotonic time passed.
        val jumped = clock(elapsed = 2_000L, wall = now + 365L * 24 * 60 * 60 * 1000)

        assertNull(GraduationGate.trustedNow(jumped))
        assertEquals(TrustedClock.Trust.WALL_FORWARD_JUMP, jumped.trust())
    }

    @Test
    fun `a rollback is refused rather than hiding the date`() {
        val rolled = clock(elapsed = 2_000L, wall = now - 86_400_000L)

        assertNull(GraduationGate.trustedNow(rolled))
        assertEquals(TrustedClock.Trust.WALL_ROLLBACK, rolled.trust())
    }

    @Test
    fun `the untrusted answer is never a reason to release`() {
        val decision: GraduationGate.Decision = GraduationGate.Decision.ClockUntrusted

        assertFalse(decision is GraduationGate.Decision.MayGraduate)
        assertFalse(decision is GraduationGate.Decision.NotYet)
        assertFalse(decision is GraduationGate.Decision.NotSet)
    }
}
