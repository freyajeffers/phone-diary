package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.ManagedDevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class DeviceOwnerScheduleCoordinatorTest {
    private val zone = ZoneId.of("America/Los_Angeles")

    private fun at(
        date: String,
        hour: Int,
        minute: Int = 0,
    ): ZonedDateTime = LocalDate.parse(date).atTime(hour, minute).atZone(zone)

    @Test
    fun `focus activity start result preserves failure for retry`() {
        assertTrue(attemptFocusActivityStart {})
        assertFalse(
            attemptFocusActivityStart {
                throw SecurityException("background start blocked")
            },
        )
    }

    @Test
    fun `nextBoundary wakes at midnight when weekday schedule transitions to weekend`() {
        val policy =
            ManagedDevicePolicy(
                bedtimeSchedule =
                    ManagedDevicePolicy.ScheduleWindow(
                        weekdays = ManagedDevicePolicy.DailyWindow(LocalTime.of(21, 0), LocalTime.of(7, 0)),
                        weekends = ManagedDevicePolicy.DailyWindow(LocalTime.of(22, 30), LocalTime.of(8, 30)),
                    ),
            )

        // 2026-11-27 is Friday; after Friday 21:00 bedtime starts, midnight transitions to Saturday's window.
        assertEquals(
            at("2026-11-28", 0, 0),
            DeviceOwnerScheduleCoordinator.nextBoundary(at("2026-11-27", 21, 5), policy),
        )
        // Once Saturday starts, the next boundary is Saturday's 08:30 bedtime end.
        assertEquals(
            at("2026-11-28", 8, 30),
            DeviceOwnerScheduleCoordinator.nextBoundary(at("2026-11-28", 0, 0), policy),
        )
    }

    @Test
    fun `nextBoundary finds Monday focus start when weekend has no focus window`() {
        val policy =
            ManagedDevicePolicy(
                focusLockTask = true,
                focusScheduleWindow =
                    ManagedDevicePolicy.ScheduleWindow(
                        weekdays = ManagedDevicePolicy.DailyWindow(LocalTime.of(8, 0), LocalTime.of(15, 0)),
                        weekends = null,
                    ),
            )

        // 2026-11-28 is Saturday; 2026-11-30 is Monday.
        assertEquals(
            at("2026-11-30", 8, 0),
            DeviceOwnerScheduleCoordinator.nextBoundary(at("2026-11-28", 10, 0), policy),
        )
    }
}
