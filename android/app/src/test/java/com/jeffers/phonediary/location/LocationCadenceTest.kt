package com.jeffers.phonediary.location

import org.junit.Assert.assertEquals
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

    @Test
    fun `a replayed fix is stale once it is older than the limit`() {
        // Passive location replays the last fix after the phone sleeps. A three-hour-old
        // position stamped with the current time reads, in the portal, as where she is
        // right now — which is worse than no sample at all.
        assertTrue(LocationCollector.isStale(fixTimeMillis = now - 3 * 60 * 60_000, nowMillis = now))
    }

    @Test
    fun `a fix inside the limit is used`() {
        assertFalse(LocationCollector.isStale(fixTimeMillis = now - 30_000, nowMillis = now))
    }

    @Test
    fun `an unknown fix time is not treated as stale`() {
        // A provider that reports time 0 has told us nothing; refusing it would drop
        // real fixes on platforms that do not fill the field.
        assertFalse(LocationCollector.isStale(fixTimeMillis = 0, nowMillis = now))
    }

    @Test
    fun `a fix more than a minute in the future is rejected as stale`() {
        assertTrue(LocationCollector.isStale(fixTimeMillis = now + 60_001, nowMillis = now))
    }

    @Test
    fun `a sample keeps the time it was measured`() {
        // The diary's timeline is built from observed_at. If a replayed fix is stamped
        // with the upload time, the page shows her somewhere she was not, hours later.
        val measuredAt = now - 3 * 60 * 60_000
        val sample =
            LocationPrecision.sample(
                latitude = 39.53,
                longitude = -119.81,
                accuracy = 8f,
                provider = "passive",
                precise = false,
                ageSeconds = 3 * 60 * 60,
                fixTimeMillis = measuredAt,
            )
        assertEquals(measuredAt, sample.fixTimeMillis)
        assertEquals(3 * 60 * 60L, sample.ageSeconds)
    }

    @Test
    fun `an event carries the instant the fix was measured`() {
        val measured = now - 3 * 60 * 60_000
        assertEquals(
            java.time.Instant
                .ofEpochMilli(measured)
                .toString(),
            LocationCollector.observedAtIso(measured, now),
        )
    }

    @Test
    fun `a sample with no fix time is stamped now`() {
        assertEquals(
            java.time.Instant
                .ofEpochMilli(now)
                .toString(),
            LocationCollector.observedAtIso(null, now),
        )
    }
}
