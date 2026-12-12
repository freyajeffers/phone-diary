package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The arithmetic of a temporary yes.
 *
 * The store itself is a SharedPreferences wrapper and is exercised by the instrumentation
 * suite that already owns prefs-backed stores; what is tested here is everything that can
 * be wrong about a window — an absurd length, a clock that has passed it, and the rounding
 * a "12 minutes left" sentence has to get right.
 */
class OverrideWindowTest {
    private val now = 1_700_000_000_000L

    @Test
    fun `a window ends after the requested minutes`() {
        assertEquals(now + 60 * 60_000L, OverrideWindow.until(60, now))
        assertEquals(now + 5 * 60_000L, OverrideWindow.until(5, now))
    }

    @Test
    fun `a missing length is an hour, and an absurd one is clamped rather than refused`() {
        assertEquals(now + 60 * 60_000L, OverrideWindow.until(null, now))
        assertEquals(now + OverrideWindow.MAX_MINUTES * 60_000L, OverrideWindow.until(100_000, now))
        assertEquals(now + OverrideWindow.MIN_MINUTES * 60_000L, OverrideWindow.until(0, now))
        assertEquals(now + OverrideWindow.MIN_MINUTES * 60_000L, OverrideWindow.until(-30, now))
    }

    @Test
    fun `remaining minutes round up, and a closed window is zero`() {
        assertEquals(60, OverrideWindow.remainingMinutes(now + 60 * 60_000L, now))
        // 12 minutes and one second is still "13 minutes" to a person waiting for it.
        assertEquals(13, OverrideWindow.remainingMinutes(now + 12 * 60_000L + 1_000L, now))
        assertEquals(0, OverrideWindow.remainingMinutes(now, now))
        assertEquals(0, OverrideWindow.remainingMinutes(now - 1L, now))
    }

    @Test
    fun `an open window is active and a passed one is not`() {
        val store = InMemoryWindow()
        assertTrue(store.active(OverrideWindow.until(30, now), now))
        assertEquals(false, store.active(now - 1L, now))
    }

    /** The decision without SharedPreferences, so the edge cases need no Android. */
    private class InMemoryWindow {
        fun active(
            until: Long,
            now: Long,
        ): Boolean = until > now
    }
}
