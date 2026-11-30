package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A child can change the device clock. A day that is chosen straight from
 * `LocalDate.now()` is therefore a budget reset button: push it forward one
 * day and yesterday's usage is gone; push it back and the same time can be
 * counted twice.
 *
 * The decision is pure here so every jump can be tested without a handset.
 */
class UsageDayTest {
    private val start = 1_000_000L

    @Test
    fun `the first day is accepted without an anchor`() {
        assertEquals("2026-11-29", UsageDay.resolve("2026-11-29", null, start))
    }

    @Test
    fun `moving the clock backwards keeps the current day`() {
        val stored = UsageDay.Stored("2026-11-29", start)
        assertEquals("2026-11-29", UsageDay.resolve("2026-11-01", stored, start + 3_600_000L))
    }

    @Test
    fun `moving the clock forward a day within hours does not wipe usage`() {
        val stored = UsageDay.Stored("2026-11-29", start)
        // Two hours of real time is not a new day, whatever the calendar says.
        assertEquals(
            "2026-11-29",
            UsageDay.resolve("2026-11-30", stored, start + 2 * 3_600_000L),
        )
    }

    @Test
    fun `a genuine next day after real time passes is accepted`() {
        val stored = UsageDay.Stored("2026-11-29", start)
        assertEquals(
            "2026-11-30",
            UsageDay.resolve("2026-11-30", stored, start + 25 * 3_600_000L),
        )
    }

    @Test
    fun `the same day is stable at any elapsed time`() {
        val stored = UsageDay.Stored("2026-11-29", start)
        assertEquals("2026-11-29", UsageDay.resolve("2026-11-29", stored, start + 99 * 3_600_000L))
    }

    @Test
    fun `a forward jump is still rejected when elapsed time goes backwards`() {
        // A reboot or a monotonic-clock anomaly must not make the guard accept a
        // new day either.
        val stored = UsageDay.Stored("2026-11-29", start)
        assertEquals("2026-11-29", UsageDay.resolve("2026-11-30", stored, 0L))
    }
}
