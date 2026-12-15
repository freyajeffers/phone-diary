package com.jeffers.phonediary.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A parent grants "pause for 10 minutes" and a child moves the clock forward:
 * the pause must not evaporate. The reverse — moving it back — must not extend
 * it either. Wall time is an input here, not the authority; elapsed time within
 * a boot is.
 */
class TrustedClockTest {
    private fun clock(
        elapsed: Long,
        wall: Long,
        boot: Long = 1L,
        anchorElapsed: Long = 1_000L,
        anchorWall: Long = 10_000L,
        anchorBoot: Long = 1L,
    ) = TrustedClock(
        elapsed = { elapsed },
        wall = { wall },
        boot = { boot },
        anchorElapsed = anchorElapsed,
        anchorWall = anchorWall,
        anchorBoot = anchorBoot,
    )

    @Test
    fun `normal progression tracks real time`() {
        // 5s of elapsed time since the anchor, so 5s of wall time.
        assertTrue(clock(elapsed = 6_000L, wall = 15_000L).nowMillis() == 15_000L)
    }

    @Test
    fun `moving the clock back cannot turn time backwards`() {
        // The device claims 09:00 after being at 10:00, but only 5s passed.
        val now = clock(elapsed = 6_000L, wall = 9_000L).nowMillis()
        assertTrue(now >= 15_000L)
    }

    @Test
    fun `moving the clock forward cannot skip time`() {
        val now = clock(elapsed = 6_000L, wall = 90_000L).nowMillis()
        assertTrue(now == 15_000L)
    }

    @Test
    fun `a reboot invalidates the monotonic anchor`() {
        // elapsedRealtime resets on boot, so the anchor is meaningless now.
        val c = clock(elapsed = 6_000L, wall = 90_000L, boot = 2L)
        assertTrue(c.nowMillis() == 90_000L)
        assertFalse(c.isAnchored())
    }

    @Test
    fun `without an anchor the clock is honest about being untrusted`() {
        val c = TrustedClock(elapsed = { 9_999L }, wall = { 77_777L }, boot = { 1L })
        assertFalse(c.isAnchored())
        assertTrue(c.nowMillis() == 77_777L)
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
        // No anchor: this class cannot vouch for wall time. It can still compare two
        // readings of one monotonic clock, which is all a same-boot pause needs — and the
        // wall clock below says the pause is over while only one second has passed.
        // Falling back to it here was the hole R12-CR-09 names.
        val c = TrustedClock(elapsed = { 2_000L }, wall = { 99_999_999L }, boot = { 1L })
        assertFalse(c.isAnchored())
        assertTrue(c.pauseActive(untilElapsed = 60_000L, untilWall = 10_000L, savedBoot = 1L))
    }

    @Test
    fun `a pause with no elapsed deadline falls back to the wall instant`() {
        // Written by a build that stored only the wall deadline. A zero is not a deadline;
        // treating it as one would end every such pause the moment this build ran.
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
