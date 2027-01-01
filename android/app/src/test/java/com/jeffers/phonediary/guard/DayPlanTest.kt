package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.GeofencePlace
import com.jeffers.phonediary.data.LocationProfiles
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PlaceProfile
import com.jeffers.phonediary.data.ProfileOverlay
import com.jeffers.phonediary.data.SchoolCalendar
import com.jeffers.phonediary.data.SchoolDayKind
import com.jeffers.phonediary.data.SchoolException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class DayPlanTest {
    private val zone = ZoneId.of("America/Los_Angeles")

    private fun at(
        hour: Int,
        minute: Int = 0,
        date: String = "2026-11-25",
    ): ZonedDateTime = LocalDate.parse(date).atTime(hour, minute).atZone(zone)

    private val morning = ManagedDevicePolicy.DailyWindow(LocalTime.of(8, 0), LocalTime.of(15, 0))
    private val evening = ManagedDevicePolicy.DailyWindow(LocalTime.of(21, 0), LocalTime.of(7, 0))

    private val base =
        ManagedDevicePolicy(
            focusLockTask = true,
            focusSchedule = morning,
            focusPackages = setOf("org.kiwix.kiwixmobile"),
            bedtime = evening,
        )

    private val school =
        GeofencePlace("school", "School", 39.54, -119.82, 400f, PlaceProfile.SCHOOL)

    private fun withProfiles(overlay: ProfileOverlay): ManagedDevicePolicy =
        base.copy(locationProfiles = LocationProfiles(true, listOf(school), mapOf(PlaceProfile.SCHOOL to overlay)))

    private fun closedCalendar(kind: SchoolDayKind = SchoolDayKind.NO_SCHOOL): SchoolCalendar {
        val day = LocalDate.parse("2026-11-25")
        return SchoolCalendar(exceptions = listOf(SchoolException(kind, day, day, summary = "Holiday")))
    }

    @Test
    fun `an ordinary day uses the weekly schedule`() {
        val plan = DayPlan.resolve(at(9), base)
        assertEquals(PlanSource.BASE_SCHEDULE, plan.source)
        assertTrue(DayPlan.focusActive(at(9), plan))
        assertFalse(DayPlan.focusActive(at(16), plan))
    }

    @Test
    fun `an imported holiday switches the school focus off`() {
        val plan = DayPlan.resolve(at(9), base.copy(calendar = closedCalendar()))
        assertEquals(PlanSource.CALENDAR_EXCEPTION, plan.source)
        assertTrue(plan.closed)
        assertFalse(DayPlan.focusActive(at(9), plan))
        assertEquals("Holiday", plan.badge)
    }

    @Test
    fun `a one-tap snow day outranks the imported calendar and the geofence`() {
        val override = ManualOverride(ManualOverride.Kind.SNOW_DAY, LocalDate.parse("2026-11-25"))
        val policy = withProfiles(ProfileOverlay(bedtime = null, focus = true, focusPackages = emptySet()))
        val plan = DayPlan.resolve(at(9), policy, school, override)
        assertEquals(PlanSource.MANUAL_OVERRIDE, plan.source)
        assertEquals("Snow day", plan.badge)
        assertFalse(DayPlan.focusActive(at(9), plan))
    }

    @Test
    fun `a command's day word names exactly one of the two days`() {
        assertEquals(ManualOverride.Kind.SNOW_DAY, ManualOverride.Kind.fromWire("snow_day"))
        assertEquals(ManualOverride.Kind.SICK_DAY, ManualOverride.Kind.fromWire("  SICK_DAY "))
        assertNull(ManualOverride.Kind.fromWire("holiday"))
        assertNull(ManualOverride.Kind.fromWire(null))
    }

    @Test
    fun `an override pressed yesterday does not apply today`() {
        val override = ManualOverride(ManualOverride.Kind.SICK_DAY, LocalDate.parse("2026-11-24"))
        val plan = DayPlan.resolve(at(9), base, null, override)
        assertEquals(PlanSource.BASE_SCHEDULE, plan.source)
        assertTrue(DayPlan.focusActive(at(9), plan))
    }

    @Test
    fun `the school geofence overlay applies its own bedtime`() {
        val overlayBedtime = ManagedDevicePolicy.DailyWindow(LocalTime.of(22, 0), LocalTime.of(6, 30))
        val plan =
            DayPlan.resolve(
                at(9),
                withProfiles(ProfileOverlay(bedtime = overlayBedtime, focus = null, focusPackages = emptySet())),
                school,
            )
        assertEquals(PlanSource.GEOFENCE_OVERLAY, plan.source)
        assertEquals(overlayBedtime, plan.bedtime)
        assertEquals("School profile", plan.badge)
    }

    @Test
    fun `an overlay with no focus opinion leaves the base focus alone`() {
        val plan =
            DayPlan.resolve(
                at(9),
                withProfiles(ProfileOverlay(bedtime = null, focus = null, focusPackages = emptySet())),
                school,
            )
        assertTrue(plan.focusEnabled)
        assertTrue(DayPlan.focusActive(at(9), plan))
    }

    @Test
    fun `a place is only consulted when profiles are enabled`() {
        val disabled = base.copy(locationProfiles = LocationProfiles(false, listOf(school), emptyMap()))
        val plan = DayPlan.resolve(at(9), disabled, school)
        assertEquals(PlanSource.BASE_SCHEDULE, plan.source)
    }

    @Test
    fun `an early release shortens the school focus window`() {
        val day = LocalDate.parse("2026-11-25")
        val calendar =
            SchoolCalendar(
                exceptions =
                    listOf(
                        SchoolException(
                            kind = SchoolDayKind.EARLY_RELEASE,
                            start = day,
                            end = day,
                            endTime = LocalTime.of(12, 30),
                            summary = "Early Release",
                        ),
                    ),
            )
        val plan = DayPlan.resolve(at(13), base.copy(calendar = calendar))
        assertEquals(PlanSource.CALENDAR_EXCEPTION, plan.source)
        assertEquals(LocalTime.of(12, 30), plan.focusWindow?.end)
        assertFalse(DayPlan.focusActive(at(13), plan))
        assertTrue(DayPlan.focusActive(at(11), plan))
    }

    @Test
    fun `a dismissal time outside the window does not stretch it`() {
        val day = LocalDate.parse("2026-11-25")
        val calendar =
            SchoolCalendar(
                exceptions =
                    listOf(
                        SchoolException(
                            kind = SchoolDayKind.EARLY_RELEASE,
                            start = day,
                            end = day,
                            endTime = LocalTime.of(23, 0),
                            summary = "Late bus",
                        ),
                    ),
            )
        val plan = DayPlan.resolve(at(14), base.copy(calendar = calendar))
        assertEquals(LocalTime.of(15, 0), plan.focusWindow?.end)
    }

    @Test
    fun `a policy with no focus window focuses all day`() {
        val plan = DayPlan.resolve(at(3), base.copy(focusSchedule = null))
        assertTrue(DayPlan.focusActive(at(3), plan))
    }

    @Test
    fun `the source names the input that decided the day`() {
        assertEquals(PlanSource.BASE_SCHEDULE, DayPlan.resolve(at(9), base).source)
        assertEquals(
            PlanSource.CALENDAR_EXCEPTION,
            DayPlan.resolve(at(9), base.copy(calendar = closedCalendar())).source,
        )
        val overlayPlan = DayPlan.resolve(at(9), withProfiles(ProfileOverlay(null, true, emptySet())), school)
        assertEquals(PlanSource.GEOFENCE_OVERLAY, overlayPlan.source)
    }

    @Test
    fun `a profile-less geofence decision leaves the plan at the base schedule`() {
        val policy = base.copy(locationProfiles = LocationProfiles(true, listOf(school), emptyMap()))
        val plan = DayPlan.resolve(at(9), policy, school)
        assertEquals(PlanSource.BASE_SCHEDULE, plan.source)
        assertNull(plan.badge)
    }

    @Test
    fun `weekday and weekend schedules resolve differently and respect overnight Friday bedtime on Saturday morning`() {
        val weekdayBed = ManagedDevicePolicy.DailyWindow(LocalTime.of(21, 0), LocalTime.of(7, 0))
        val weekendBed = ManagedDevicePolicy.DailyWindow(LocalTime.of(22, 30), LocalTime.of(8, 30))
        val homework = ManagedDevicePolicy.DailyWindow(LocalTime.of(16, 0), LocalTime.of(18, 0))
        val policy =
            ManagedDevicePolicy(
                schedules =
                    ManagedDevicePolicy.PolicySchedules(
                        bedtime =
                            ManagedDevicePolicy.WeeklySchedule(
                                weekdays = listOf(weekdayBed),
                                weekends = listOf(weekendBed),
                            ),
                        focus =
                            listOf(
                                ManagedDevicePolicy.FocusRoutine(
                                    name = "Homework",
                                    enabled = true,
                                    allowPackages = setOf("org.kiwix.kiwixmobile"),
                                    schedule = ManagedDevicePolicy.WeeklySchedule(weekdays = listOf(homework)),
                                ),
                            ),
                    ),
            )

        // 2026-11-27 is Friday; 2026-11-28 is Saturday.
        val fridayHomework = at(16, 30, "2026-11-27")
        val fridayPlan = DayPlan.resolve(fridayHomework, policy)
        assertTrue(DayPlan.focusActive(fridayHomework, fridayPlan))
        assertEquals(
            at(18, 0, "2026-11-27").toInstant().toEpochMilli(),
            DayPlan.focusEndMillis(fridayHomework, policy, fridayPlan),
        )

        val saturdayMorning = at(6, 0, "2026-11-28")
        val saturdayPlan = DayPlan.resolve(saturdayMorning, policy)
        assertEquals(weekendBed, saturdayPlan.bedtime)
        assertFalse(DayPlan.focusActive(at(16, 30, "2026-11-28"), saturdayPlan))
        // Friday's overnight 21:00-07:00 bedtime still holds at Saturday 06:00 and ends at 07:00.
        assertEquals(
            at(7, 0, "2026-11-28").toInstant().toEpochMilli(),
            DayPlan.bedtimeEndMillis(saturdayMorning, policy, saturdayPlan),
        )
        assertNull(DayPlan.bedtimeEndMillis(at(7, 30, "2026-11-28"), policy, saturdayPlan))
    }
}
