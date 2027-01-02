package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.GeofencePlace
import com.jeffers.phonediary.data.LocationProfiles
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PlaceProfile
import com.jeffers.phonediary.data.ProfileOverlay
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class ActiveRestrictionsTest {
    private val zone = ZoneId.of("America/Los_Angeles")

    private fun at(
        hour: Int,
        minute: Int = 0,
        date: String = "2026-11-25",
    ): ZonedDateTime = LocalDate.parse(date).atTime(hour, minute).atZone(zone)

    private val schoolFocus = ManagedDevicePolicy.DailyWindow(LocalTime.of(8, 0), LocalTime.of(15, 0))
    private val bedtime = ManagedDevicePolicy.DailyWindow(LocalTime.of(21, 0), LocalTime.of(7, 0))

    @Test
    fun `no pause and inactive schedules produce no active restrictions`() {
        val policy = ManagedDevicePolicy(focusLockTask = true, focusSchedule = schoolFocus, bedtime = bedtime)
        val result =
            ActiveRestrictions.resolve(
                now = at(16, 30),
                policy = policy,
                pauseDeadline = null,
                locale = Locale.US,
            )
        assertFalse(result.hasAny)
        assertNull(result.pauseUntilText)
        assertNull(result.bedtimeUntilText)
        assertFalse(result.focusActive)
        assertNull(result.focusUntilText)
    }

    @Test
    fun `an active parent pause formats its end time in the phone locale`() {
        val until = at(17, 45).toInstant().toEpochMilli()
        val deadline = PauseDeadline(untilWall = until, untilElapsed = 60_000L, boot = 1L)
        val result =
            ActiveRestrictions.resolve(
                now = at(16, 30),
                policy = null,
                pauseDeadline = deadline,
                locale = Locale.US,
            )
        assertTrue(result.hasAny)
        assertEquals("5:45 PM", result.pauseUntilText)
        assertNull(result.bedtimeUntilText)
        assertFalse(result.focusActive)
    }

    @Test
    fun `an active bedtime window reports its end time using LocaleTime`() {
        val policy = ManagedDevicePolicy(bedtime = bedtime)
        val us =
            ActiveRestrictions.resolve(
                now = at(22, 15),
                policy = policy,
                pauseDeadline = null,
                locale = Locale.US,
            )
        assertTrue(us.hasAny)
        assertEquals("7:00 AM", us.bedtimeUntilText)
        assertNull(us.pauseUntilText)
        assertFalse(us.focusActive)

        val es =
            ActiveRestrictions.resolve(
                now = at(22, 15),
                policy = policy,
                pauseDeadline = null,
                locale = Locale.forLanguageTag("es-ES"),
            )
        assertEquals("7:00", es.bedtimeUntilText)
    }

    @Test
    fun `an active focus schedule reports focusActive and its end time`() {
        val policy = ManagedDevicePolicy(focusLockTask = true, focusSchedule = schoolFocus)
        val result =
            ActiveRestrictions.resolve(
                now = at(10, 0),
                policy = policy,
                pauseDeadline = null,
                locale = Locale.US,
            )
        assertTrue(result.hasAny)
        assertTrue(result.focusActive)
        assertEquals("3:00 PM", result.focusUntilText)
    }

    @Test
    fun `all-day focus without a window reports focusActive with no end time`() {
        val policy = ManagedDevicePolicy(focusLockTask = true, focusSchedule = null)
        val result =
            ActiveRestrictions.resolve(
                now = at(10, 0),
                policy = policy,
                pauseDeadline = null,
                locale = Locale.US,
            )
        assertTrue(result.hasAny)
        assertTrue(result.focusActive)
        assertNull(result.focusUntilText)
    }

    @Test
    fun `a snow day override clears scheduled focus while keeping bedtime`() {
        val policy = ManagedDevicePolicy(focusLockTask = true, focusSchedule = schoolFocus, bedtime = bedtime)
        val override = ManualOverride(ManualOverride.Kind.SNOW_DAY, LocalDate.parse("2026-11-25"))
        val result =
            ActiveRestrictions.resolve(
                now = at(10, 0),
                policy = policy,
                pauseDeadline = null,
                override = override,
                locale = Locale.US,
            )
        assertFalse(result.hasAny)
        assertFalse(result.focusActive)
    }

    @Test
    fun `geofence overlay bedtime is respected`() {
        val place = GeofencePlace("grandma", "Grandma", 39.54, -119.82, 400f, PlaceProfile.HOME)
        val overlayBedtime = ManagedDevicePolicy.DailyWindow(LocalTime.of(20, 0), LocalTime.of(8, 30))
        val policy =
            ManagedDevicePolicy(
                bedtime = bedtime,
                locationProfiles =
                    LocationProfiles(
                        enabled = true,
                        places = listOf(place),
                        overlays =
                            mapOf(
                                PlaceProfile.HOME to
                                    ProfileOverlay(
                                        bedtime = overlayBedtime,
                                        focus = null,
                                        focusPackages = emptySet(),
                                    ),
                            ),
                    ),
            )
        val result =
            ActiveRestrictions.resolve(
                now = at(20, 30),
                policy = policy,
                pauseDeadline = null,
                place = place,
                locale = Locale.US,
            )
        assertTrue(result.hasAny)
        assertEquals("8:30 AM", result.bedtimeUntilText)
    }

    @Test
    fun `combined pause, bedtime, and focus restrictions are all reported together`() {
        val until = at(23, 30).toInstant().toEpochMilli()
        val deadline = PauseDeadline(untilWall = until, untilElapsed = 60_000L, boot = 1L)
        val policy = ManagedDevicePolicy(focusLockTask = true, focusSchedule = null, bedtime = bedtime)
        val result =
            ActiveRestrictions.resolve(
                now = at(22, 0),
                policy = policy,
                pauseDeadline = deadline,
                locale = Locale.US,
            )
        assertTrue(result.hasAny)
        assertEquals("11:30 PM", result.pauseUntilText)
        assertEquals("7:00 AM", result.bedtimeUntilText)
        assertTrue(result.focusActive)
        assertNull(result.focusUntilText)
    }

    @Test
    fun `home tab places limits and guard sections before push notice cards`() {
        val home = mainSource("java/com/jeffers/phonediary/screens/PairedHomeTab.kt")
        val limitsPos = home.indexOf("LimitsSection()")
        val guardPos = home.indexOf("GuardSection()")
        val noticePos = home.indexOf("PairedNoticeCards(")
        assertTrue("LimitsSection must appear on PairedHomeTab", limitsPos >= 0)
        assertTrue("GuardSection must appear on PairedHomeTab", guardPos > limitsPos)
        assertTrue(
            "PairedNoticeCards must appear after LimitsSection and GuardSection",
            noticePos > guardPos,
        )
    }
}
