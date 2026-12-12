package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The last-gasp sync's arithmetic.
 *
 * A phone that dies at 3% must not read as a phone switched off on purpose, and the guard
 * that arranges the final word must not turn every brief dip below the line into a second
 * full sync. Those are the two behaviours here.
 */
class BatteryLowTest {
    @Test
    fun `a battery level becomes a whole percent`() {
        assertEquals(3, BatteryLow.percent(level = 3, scale = 100))
        assertEquals(15, BatteryLow.percent(level = 1500, scale = 10000))
        assertEquals(0, BatteryLow.percent(level = 0, scale = 100))
        // The broadcast rounds; a level a hair above the scale is still full, not 101%.
        assertEquals(100, BatteryLow.percent(level = 105, scale = 100))
    }

    @Test
    fun `an unreadable level is null rather than zero`() {
        // A missing extra arrives as -1, and a zero scale would divide by zero. Neither is
        // "the battery is empty": a phone reporting 0% when it cannot read the level would
        // produce a terrifying diary entry.
        assertNull(BatteryLow.percent(level = -1, scale = 100))
        assertNull(BatteryLow.percent(level = 50, scale = 0))
        assertNull(BatteryLow.percent(level = 50, scale = -1))
    }

    @Test
    fun `the first low battery of the day syncs`() {
        assertTrue(BatteryLow.shouldSync(lastGaspAtMillis = 0L, now = 1_700_000_000_000L))
    }

    @Test
    fun `a second crossing inside the gap is the same flat battery`() {
        val now = 1_700_000_000_000L
        val gap = BatteryLow.MIN_GAP_MILLIS
        assertFalse(BatteryLow.shouldSync(lastGaspAtMillis = now - 1_000L, now = now))
        assertFalse(BatteryLow.shouldSync(lastGaspAtMillis = now - gap + 1, now = now))
        assertTrue(BatteryLow.shouldSync(lastGaspAtMillis = now - gap, now = now))
        assertTrue(BatteryLow.shouldSync(lastGaspAtMillis = now - gap * 4, now = now))
    }

    @Test
    fun `a clock that has gone backwards does not wedge the guard`() {
        val now = 1_700_000_000_000L
        // A reboot or a timezone correction can put "last time" in the future. Treating that
        // as "we already synced" would silence the phone for as long as the clock is wrong.
        assertTrue(BatteryLow.shouldSync(lastGaspAtMillis = now + 60_000L, now = now))
    }

    @Test
    fun `the gap is ten minutes`() {
        assertEquals(10 * 60 * 1000L, BatteryLow.MIN_GAP_MILLIS)
    }
}
