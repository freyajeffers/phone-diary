package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.ManagedDevicePolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * When the camera is off, without a phone.
 *
 * The two mistakes worth preventing are asymmetric: a camera that stays off into the school
 * morning is an obvious bug a family notices, while a camera that quietly stays on all night
 * is the one nobody sees. So both edges of the window are asserted, plus the three cases
 * where the switch must do nothing at all.
 */
class CameraPauseTest {
    private val night = ManagedDevicePolicy.DailyWindow(LocalTime.of(21, 0), LocalTime.of(7, 0))

    private fun at(
        hour: Int,
        minute: Int = 0,
    ): ZonedDateTime = ZonedDateTime.of(2026, 12, 10, hour, minute, 0, 0, ZoneId.of("America/Los_Angeles"))

    private fun policy(
        camera: Boolean = true,
        bedtime: ManagedDevicePolicy.DailyWindow? = night,
    ): ManagedDevicePolicy = ManagedDevicePolicy(bedtime = bedtime, cameraDuringBedtime = camera)

    @Test
    fun `the camera is off inside an overnight bedtime`() {
        assertTrue(CameraPause.shouldDisable(policy(), at(21, 0)))
        assertTrue(CameraPause.shouldDisable(policy(), at(23, 30)))
        assertTrue(CameraPause.shouldDisable(policy(), at(0, 5)))
        assertTrue(CameraPause.shouldDisable(policy(), at(6, 59)))
    }

    @Test
    fun `the camera is on outside it, including the first minute after`() {
        assertFalse(CameraPause.shouldDisable(policy(), at(7, 0)))
        assertFalse(CameraPause.shouldDisable(policy(), at(12, 0)))
        assertFalse(CameraPause.shouldDisable(policy(), at(20, 59)))
    }

    @Test
    fun `a daytime window is a window too`() {
        val school = ManagedDevicePolicy.DailyWindow(LocalTime.of(8, 0), LocalTime.of(15, 0))
        assertTrue(CameraPause.shouldDisable(policy(bedtime = school), at(9, 0)))
        assertFalse(CameraPause.shouldDisable(policy(bedtime = school), at(20, 0)))
    }

    @Test
    fun `the switch does nothing when it is off or when there is no bedtime`() {
        assertFalse(CameraPause.shouldDisable(policy(camera = false), at(23, 0)))
        assertFalse(CameraPause.shouldDisable(policy(bedtime = null), at(23, 0)))
        val zeroLength = ManagedDevicePolicy.DailyWindow(LocalTime.of(21, 0), LocalTime.of(21, 0))
        assertFalse(CameraPause.shouldDisable(policy(bedtime = zeroLength), at(21, 0)))
    }

    @Test
    fun `weekday and weekend bedtime windows control camera pause by day of week`() {
        val split =
            ManagedDevicePolicy(
                cameraDuringBedtime = true,
                bedtimeSchedule =
                    ManagedDevicePolicy.ScheduleWindow(
                        weekdays = ManagedDevicePolicy.DailyWindow(LocalTime.of(21, 0), LocalTime.of(7, 0)),
                        weekends = ManagedDevicePolicy.DailyWindow(LocalTime.of(23, 0), LocalTime.of(8, 30)),
                    ),
            )
        // 2026-12-10 is Thursday; 2026-12-12 is Saturday.
        val thursdayNight = ZonedDateTime.of(2026, 12, 10, 21, 30, 0, 0, ZoneId.of("America/Los_Angeles"))
        val saturdayNight = ZonedDateTime.of(2026, 12, 12, 21, 30, 0, 0, ZoneId.of("America/Los_Angeles"))
        assertTrue(CameraPause.shouldDisable(split, thursdayNight))
        assertFalse(CameraPause.shouldDisable(split, saturdayNight))
    }
}
