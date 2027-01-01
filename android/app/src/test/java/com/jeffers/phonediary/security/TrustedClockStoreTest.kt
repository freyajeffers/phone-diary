package com.jeffers.phonediary.security

import com.jeffers.phonediary.guard.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The trusted clock's memory across restarts (KB-S0-4B2, R12-CR-07/09).
 *
 * The anchor is what a moved clock would like to rewrite, so the rules that matter are the ones
 * about refusing: a value that does not open is no trusted time, a server time behind the floor is
 * refused, and a stored document whose numbers are impossible is empty rather than an anchor in the
 * future.
 */
class TrustedClockStoreTest {
    private val prefs = FakeSharedPreferences()

    /** Reversible, so a test can tell "does not open" from "was never written". */
    private val seal: (ByteArray) -> String = { "sealed:" + String(it, Charsets.UTF_8) }

    private val open: (String) -> ByteArray? = { stored ->
        stored.removePrefix("sealed:").takeIf { stored.startsWith("sealed:") }?.toByteArray(Charsets.UTF_8)
    }

    private var elapsed = 1_000L
    private var wall = 100_000L
    private var boot = 5L

    private fun store() =
        TrustedClockStore(
            preferences = prefs,
            seal = seal,
            open = open,
            elapsed = { elapsed },
            wall = { wall },
            boot = { boot },
        )

    @Test
    fun `a fresh install has no trusted time`() {
        assertEquals(TrustedTimeAnchor.EMPTY, store().anchor())
        assertEquals(TrustedClock.Trust.NO_ANCHOR, store().clock().trust())
    }

    @Test
    fun `learning the server time anchors the clock`() {
        assertTrue(store().learn(1_796_745_600_000L))

        val clock = store().clock()
        assertEquals(TrustedClock.Trust.ANCHORED, clock.trust())
        assertEquals(1_796_745_600_000L, clock.trustedNowMillis())
    }

    @Test
    fun `the anchor advances on the monotonic clock, not the wall clock`() {
        store().learn(1_796_745_600_000L)
        // Ten minutes of monotonic time later, with the wall clock moved forward a year.
        elapsed = 1_000L + 600_000L
        wall = 100_000L + 365L * 24 * 60 * 60 * 1000

        val clock = store().clock()

        assertEquals(TrustedClock.Trust.WALL_FORWARD_JUMP, clock.trust())
        assertEquals(1_796_745_600_000L + 600_000L, clock.nowMillis())
    }

    @Test
    fun `a reboot leaves the clock unanchored but keeps the floor`() {
        store().learn(1_796_745_600_000L)
        boot = 6L
        elapsed = 10L
        wall = 1_796_745_600_000L - 86_400_000L

        val clock = store().clock()

        assertEquals(TrustedClock.Trust.WALL_ROLLBACK, clock.trust())
    }

    @Test
    fun `a server time behind the floor is refused`() {
        assertTrue(store().learn(1_796_745_600_000L))

        // An hour and a day behind: a rolled-back clock asking to be believed.
        assertFalse(store().learn(1_796_745_600_000L - 86_400_000L))
        assertEquals(1_796_745_600_000L, store().anchor().anchorWall)
    }

    @Test
    fun `a server time slightly behind is accepted as a correction`() {
        store().learn(1_796_745_600_000L)

        // Five minutes behind: inside the allowed lag, so it is a correction.
        assertTrue(store().learn(1_796_745_600_000L - 300_000L))
    }

    @Test
    fun `an edited anchor does not open and is no trusted time`() {
        store().learn(1_796_745_600_000L)
        prefs.edit().putString("anchor", "not-sealed-by-this-phone").apply()

        assertEquals(TrustedTimeAnchor.EMPTY, store().anchor())
        assertEquals(TrustedClock.Trust.NO_ANCHOR, store().clock().trust())
    }

    @Test
    fun `an impossible document is empty rather than an anchor in the future`() {
        // No boot, no instant: this names no observation at all.
        prefs
            .edit()
            .putString("anchor", seal("pdtc1|0|0|5|-1|9999".toByteArray(Charsets.UTF_8)))
            .apply()

        assertEquals(TrustedTimeAnchor.EMPTY, store().anchor())
    }

    @Test
    fun `a floor above the anchor is kept, because it only makes the clock stricter`() {
        // A high-water mark can legitimately sit above the newest anchor after a correction;
        // discarding it would forget the rollback bound.
        prefs
            .edit()
            .putString("anchor", seal("pdtc1|1000|1000|5|7|9999".toByteArray(Charsets.UTF_8)))
            .apply()

        assertEquals(9_999L, store().anchor().floor)
        assertEquals(1_000L, store().anchor().anchorWall)
    }

    @Test
    fun `raising the floor never lowers it`() {
        store().learn(1_000L)

        assertTrue(store().raiseFloor(2_000L))
        assertFalse(store().raiseFloor(1_500L))
        assertEquals(2_000L, store().anchor().floor)
    }

    @Test
    fun `a zero or negative candidate is not a trusted instant`() {
        assertFalse(store().raiseFloor(0L))
        assertFalse(store().raiseFloor(-5L))
        assertEquals(TrustedTimeAnchor.EMPTY, store().anchor())
    }

    @Test
    fun `learning refuses a non-positive server time`() {
        assertFalse(store().learn(0L))
        assertFalse(store().learn(-1L))
        assertEquals(TrustedTimeAnchor.EMPTY, store().anchor())
    }
}
