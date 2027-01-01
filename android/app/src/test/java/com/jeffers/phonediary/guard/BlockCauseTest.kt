package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.ManagedDevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The four causes, and the window arithmetic bedtime needs.
 *
 * The guard writes the cause on every block it launches, so [BlockCause.resolve] is mostly
 * a lookup; the fallbacks are for an intent that names none, and they are the part worth
 * pinning. A pause arrives with a zero budget too — which is why it is read before "no
 * budget means always blocked", or a paused phone would tell a child the app is forbidden.
 */
class BlockCauseTest {
    private val pacific = ZoneId.of("America/Los_Angeles")

    @Test
    fun `an explicit wire value wins`() {
        for (cause in BlockCause.entries) {
            assertEquals(cause, BlockCause.resolve(cause.wireValue, paused = false, budgetSeconds = 1800))
        }
    }

    @Test
    fun `an intent with no cause falls back to the best reading of its facts`() {
        assertEquals(BlockCause.PARENT_PAUSE, BlockCause.resolve(null, paused = true, budgetSeconds = 0))
        assertEquals(BlockCause.ALWAYS_BLOCKED, BlockCause.resolve(null, paused = false, budgetSeconds = 0))
        assertEquals(BlockCause.DAILY_LIMIT, BlockCause.resolve(null, paused = false, budgetSeconds = 1800))
        assertEquals("an unknown wire value is not a cause", BlockCause.DAILY_LIMIT, BlockCause.resolve("nonsense", false, 60))
    }

    @Test
    fun `only a daily limit may ask for more time`() {
        assertTrue(BlockCause.DAILY_LIMIT.allowsTimeRequest)
        assertFalse(BlockCause.DAILY_CAP.allowsTimeRequest)
        assertFalse(BlockCause.CATEGORY_LIMIT.allowsTimeRequest)
        assertFalse(BlockCause.BEDTIME_DOWNTIME.allowsTimeRequest)
        assertFalse(BlockCause.FOCUS_ROUTINE.allowsTimeRequest)
        assertFalse(BlockCause.PARENT_PAUSE.allowsTimeRequest)
        assertFalse(BlockCause.ALWAYS_BLOCKED.allowsTimeRequest)
    }

    @Test
    fun `each cause carries the word its badge shows`() {
        assertEquals("Daily limit", BlockCause.DAILY_LIMIT.badgeLabel)
        assertEquals("Daily cap", BlockCause.DAILY_CAP.badgeLabel)
        assertEquals("Category limit", BlockCause.CATEGORY_LIMIT.badgeLabel)
        assertEquals("Bedtime", BlockCause.BEDTIME_DOWNTIME.badgeLabel)
        assertEquals("Focus routine", BlockCause.FOCUS_ROUTINE.badgeLabel)
        assertEquals("Paused by parent", BlockCause.PARENT_PAUSE.badgeLabel)
        assertEquals("Not available", BlockCause.ALWAYS_BLOCKED.badgeLabel)
    }

    @Test
    fun `bedtime ends the next morning when the window runs over midnight`() {
        val window = ManagedDevicePolicy.DailyWindow(start = LocalTime.of(21, 0), end = LocalTime.of(7, 0))
        val lateEvening = ZonedDateTime.of(2026, 12, 6, 23, 0, 0, 0, pacific)

        val endsAt = BlockCause.bedtimeEndMillis(lateEvening, window)

        val expected = ZonedDateTime.of(2026, 12, 7, 7, 0, 0, 0, pacific).toInstant().toEpochMilli()
        assertEquals(expected, endsAt)
    }

    @Test
    fun `bedtime that is not active has no end`() {
        val window = ManagedDevicePolicy.DailyWindow(start = LocalTime.of(21, 0), end = LocalTime.of(7, 0))
        val midday = ZonedDateTime.of(2026, 12, 6, 12, 0, 0, 0, pacific)

        assertNull(BlockCause.bedtimeEndMillis(midday, window))
        assertNull("a family with no bedtime has no window", BlockCause.bedtimeEndMillis(midday, null))
    }

    @Test
    fun `an evening bedtime that ends before midnight keeps its own day`() {
        val window = ManagedDevicePolicy.DailyWindow(start = LocalTime.of(19, 0), end = LocalTime.of(20, 30))
        val evening = ZonedDateTime.of(2026, 12, 6, 19, 15, 0, 0, pacific)

        val expected = ZonedDateTime.of(2026, 12, 6, 20, 30, 0, 0, pacific).toInstant().toEpochMilli()
        assertEquals(expected, BlockCause.bedtimeEndMillis(evening, window))
    }
}
