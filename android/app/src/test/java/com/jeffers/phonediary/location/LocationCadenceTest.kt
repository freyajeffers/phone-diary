package com.jeffers.phonediary.location

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How often a child is located. Pure arithmetic because an off-by-one here is the
 * difference between 96 points a day and a movement track.
 */
class LocationCadenceTest {

    private val interval = 900L // fifteen minutes
    private val now = 1_700_000_000_000L

    @Test
    fun `the first sample is always due`() {
        assertTrue(LocationCollector.isDue(lastSampleMillis = 0, nowMillis = now, intervalSeconds = interval))
    }

    @Test
    fun `nothing is sampled before the interval elapses`() {
        assertFalse(
            LocationCollector.isDue(
                lastSampleMillis = now - (interval - 1) * 1000L,
                nowMillis = now,
                intervalSeconds = interval,
            ),
        )
    }

    @Test
    fun `a sample is due exactly on the boundary, not one tick later`() {
        assertTrue(
            LocationCollector.isDue(
                lastSampleMillis = now - interval * 1000L,
                nowMillis = now,
                intervalSeconds = interval,
            ),
        )
    }

    @Test
    fun `a clock that moved backwards does not stall collection`() {
        // The device clock can jump (NTP, a timezone change). Comparing against a
        // stamp in the future would record nothing until it caught up, leaving a gap
        // nobody could explain.
        assertTrue(LocationCollector.isDue(lastSampleMillis = now + 60_000, nowMillis = now, intervalSeconds = interval))
    }
}
