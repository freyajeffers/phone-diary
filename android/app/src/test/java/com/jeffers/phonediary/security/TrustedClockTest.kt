package com.jeffers.phonediary.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A parent grants "pause for 10 minutes" and a child moves the clock forward: the pause must not
 * evaporate. The reverse — moving it back — must not extend it either. Wall time is an input here,
 * not the authority; elapsed time within a boot is.
 *
 * The second half is the trust verdict: a clock is believed only when a *vouched* anchor from this
 * boot exists and the wall clock has not moved since it. The projection is relative, so a clock that
 * is wrong but stable is anchored (its trusted instant is the server's, not the phone's), while one
 * that was moved either way past the threshold is reported rather than averaged away.
 */
class TrustedClockTest {
    private fun anchor(
        trustedWall: Long = 10_000L,
        localWall: Long = 10_000L,
        elapsed: Long = 1_000L,
        boot: Long = 1L,
        vouched: Boolean = true,
    ) = TrustedClock.Anchor(trustedWall, localWall, elapsed, boot, vouched)

    private fun clock(
        elapsed: Long,
        wall: Long,
        boot: Long = 1L,
        anchor: TrustedClock.Anchor? = anchor(),
        floor: Long? = null,
    ) = TrustedClock(
        elapsed = { elapsed },
        wall = { wall },
        boot = { boot },
        anchor = anchor,
        trustedWallFloor = floor,
    )

    @Test
    fun `normal progression tracks real time`() {
        // 5s of elapsed time since the anchor, so 5s of wall time.
        assertEquals(15_000L, clock(elapsed = 6_000L, wall = 15_000L).nowMillis())
        assertEquals(TrustedClock.Trust.ANCHORED, clock(elapsed = 6_000L, wall = 15_000L).trust())
    }

    @Test
    fun `moving the clock back cannot turn time backwards`() {
        // The device claims 09:00 after being at 10:00, but only 5s passed.
        val now = clock(elapsed = 6_000L, wall = 9_000L).nowMillis()
        assertTrue(now >= 15_000L)
    }

    @Test
    fun `moving the clock forward cannot skip time`() {
        assertEquals(15_000L, clock(elapsed = 6_000L, wall = 90_000L).nowMillis())
    }

    @Test
    fun `a reboot invalidates the monotonic anchor`() {
        // elapsedRealtime resets on boot, so the anchor is meaningless now.
        val c = clock(elapsed = 6_000L, wall = 90_000L, boot = 2L)
        assertEquals(90_000L, c.nowMillis())
        assertFalse(c.isAnchored())
        assertEquals(TrustedClock.Trust.BOOT_CHANGED, c.trust())
    }

    @Test
    fun `without an anchor the clock is honest about being untrusted`() {
        val c = TrustedClock(elapsed = { 9_999L }, wall = { 77_777L }, boot = { 1L })
        assertFalse(c.isAnchored())
        assertEquals(77_777L, c.nowMillis())
        assertEquals(TrustedClock.Trust.NO_ANCHOR, c.trust())
    }

    @Test
    fun `an anchor this phone made from its own clock is not evidence`() {
        // The numbers agree perfectly, and agreeing with the clock they were made from proves
        // nothing: only a vouched anchor can say the instant was ever right.
        val c = clock(elapsed = 6_000L, wall = 15_000L, anchor = anchor(vouched = false))
        assertEquals(TrustedClock.Trust.NO_ANCHOR, c.trust())
        assertNull(c.trustedNowMillis())
    }

    @Test
    fun `a wall clock moved back past the threshold is reported`() {
        // Three minutes behind the projection, so more than the two-minute tolerance.
        val c = clock(elapsed = 6_000L, wall = 15_000L - 180_000L)
        assertEquals(TrustedClock.Trust.WALL_ROLLBACK, c.trust())
        assertNull("a caller needing trusted time gets nothing", c.trustedNowMillis())
    }

    @Test
    fun `a wall clock moved forward past the threshold is reported`() {
        val c = clock(elapsed = 6_000L, wall = 15_000L + 180_000L)
        assertEquals(TrustedClock.Trust.WALL_FORWARD_JUMP, c.trust())
        assertNull(c.trustedNowMillis())
    }

    @Test
    fun `drift inside the threshold is still anchored`() {
        // Ninety seconds off: an ordinary unsynchronised clock, not a move.
        assertEquals(TrustedClock.Trust.ANCHORED, clock(elapsed = 6_000L, wall = 15_000L + 90_000L).trust())
        assertEquals(TrustedClock.Trust.ANCHORED, clock(elapsed = 6_000L, wall = 15_000L - 90_000L).trust())
    }

    @Test
    fun `a phone whose clock is wrong but stable is anchored, and answers the trusted instant`() {
        // The phone is an hour behind the server and has not moved since the anchor: the skew
        // between them is not a clock change, and the answer is the server's instant plus elapsed.
        val c = clock(elapsed = 6_000L, wall = 15_000L - 3_600_000L, anchor = anchor(localWall = 10_000L - 3_600_000L))
        assertEquals(TrustedClock.Trust.ANCHORED, c.trust())
        assertEquals(15_000L, c.trustedNowMillis())
    }

    @Test
    fun `a rollback below the trusted floor is caught after a reboot`() {
        // The anchor is from another boot and cannot be projected, but the floor survives it:
        // epoch time does not go backwards by itself.
        val c = clock(elapsed = 10L, wall = 1_000_000L, boot = 2L, floor = 2_000_000L)
        assertEquals(TrustedClock.Trust.WALL_ROLLBACK, c.trust())
        assertNull(c.trustedNowMillis())
    }

    @Test
    fun `a forward jump does not move the trusted clock`() {
        // The wall clock says a year later; the anchored answer is elapsed-based.
        val c = clock(elapsed = 6_000L, wall = 15_000L + 365L * 24 * 60 * 60 * 1000)
        assertEquals(TrustedClock.Trust.WALL_FORWARD_JUMP, c.trust())
        assertEquals(15_000L, c.nowMillis())
    }

    @Test
    fun `a pause ends on elapsed time, not on a jumped wall clock`() {
        val c = clock(elapsed = 6_000L, wall = 99_999L)
        // Deadline was 10s after the anchor in elapsed time; only 5s passed.
        assertTrue(c.pauseActive(untilElapsed = 11_000L, untilWall = 20_000L, savedBoot = 1L))
    }

    @Test
    fun `a pause does not survive moving the clock backwards`() {
        val c = clock(elapsed = 20_000L, wall = 5_000L)
        // 19s of elapsed time have passed; the wall clock lies about it.
        assertFalse(c.pauseActive(untilElapsed = 11_000L, untilWall = 20_000L, savedBoot = 1L))
    }

    @Test
    fun `an unanchored pause on this boot is still measured monotonically`() {
        // No anchor: this class cannot vouch for wall time. It can still compare two readings of one
        // monotonic clock, which is all a same-boot pause needs — and the wall clock below says the
        // pause is over while only one second has passed. Falling back to it here was the hole
        // R12-CR-09 names.
        val c = TrustedClock(elapsed = { 2_000L }, wall = { 99_999_999L }, boot = { 1L })
        assertFalse(c.isAnchored())
        assertTrue(c.pauseActive(untilElapsed = 60_000L, untilWall = 10_000L, savedBoot = 1L))
    }

    @Test
    fun `a pause with no elapsed deadline falls back to the wall instant`() {
        // Written by a build that stored only the wall deadline. A zero is not a deadline; treating
        // it as one would end every such pause the moment this build ran.
        val c = TrustedClock(elapsed = { 2_000L }, wall = { 5_000L }, boot = { 1L })
        assertTrue(c.pauseActive(untilElapsed = 0L, untilWall = 10_000L, savedBoot = 1L))
        assertFalse(c.pauseActive(untilElapsed = 0L, untilWall = 1_000L, savedBoot = 1L))
    }

    @Test
    fun `a pause from before a reboot falls back to its wall deadline`() {
        val c = clock(elapsed = 2_000L, wall = 15_000L, boot = 2L)
        assertTrue(c.pauseActive(untilElapsed = 11_000L, untilWall = 20_000L, savedBoot = 1L))
        assertFalse(c.pauseActive(untilElapsed = 11_000L, untilWall = 14_000L, savedBoot = 1L))
    }
}
