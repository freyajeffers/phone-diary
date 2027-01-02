package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.GeofencePlace
import com.jeffers.phonediary.data.LocationProfiles
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PlaceProfile
import com.jeffers.phonediary.data.SchoolCalendar
import com.jeffers.phonediary.data.SchoolDayKind
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * One-tap "snow day" or "sick day", stored on the device for the day it was pressed.
 *
 * A district does not publish a snow day in advance, and a parent should not have to edit
 * the signed policy from a school car park to stop Focus Mode nagging a sick child. The
 * override is local, expires at midnight, and is the highest-precedence input precisely
 * because it is the parent's most recent, most specific decision.
 */
data class ManualOverride(
    val kind: Kind,
    val date: LocalDate,
) {
    enum class Kind(
        val label: String,
    ) {
        NONE(""),
        SNOW_DAY("Snow day"),
        SICK_DAY("Sick day"),

        ;

        companion object {
            /**
             * The word a `day_override` command carries, or null when it names neither day.
             *
             * The wire words are the policy's own names for the two days, so a command and
             * a policy can never disagree about what "sick day" is called.
             */
            fun fromWire(value: String?): Kind? =
                when (value?.trim()?.lowercase()) {
                    "snow_day" -> SNOW_DAY
                    "sick_day" -> SICK_DAY
                    else -> null
                }
        }
    }

    fun appliesOn(other: LocalDate): Boolean = kind != Kind.NONE && date == other

    companion object {
        val NONE: ManualOverride = ManualOverride(Kind.NONE, LocalDate.MIN)
    }
}

/** Which input decided today's plan, in the precedence the policy promises. */
enum class PlanSource {
    MANUAL_OVERRIDE,
    CALENDAR_EXCEPTION,
    GEOFENCE_OVERLAY,
    BASE_SCHEDULE,
}

/**
 * Today's resolved rules, before a single clock comparison.
 *
 * The phone has four inputs that all claim to describe "a school day": what a parent
 * pressed this morning, the imported district calendar, the profile for where the phone
 * is, and the ordinary weekly schedule. Precedence is fixed — manual over calendar over
 * geofence over base — so a snow day is never overruled by a school-hours geofence, and a
 * holiday the district published is not undone by the phone still being at home.
 */
data class DayPlan(
    val source: PlanSource,
    val bedtime: ManagedDevicePolicy.DailyWindow?,
    val focusEnabled: Boolean,
    val focusWindow: ManagedDevicePolicy.DailyWindow?,
    val focusPackages: Set<String>,
    val badge: String?,
    val calendarKind: SchoolDayKind? = null,
    val closed: Boolean = false,
    val bedtimeWindows: List<ManagedDevicePolicy.DailyWindow> = listOfNotNull(bedtime),
    val focusWindows: List<ManagedDevicePolicy.DailyWindow> = listOfNotNull(focusWindow),
) {
    companion object {
        /**
         * The plan for [now], from the policy plus the two runtime inputs.
         *
         * [place] is the geofence the platform last reported, or null when profiles are
         * off, unconsented, or the phone is between places. Nothing here reads a location
         * itself: the caller has already turned a transition into a place.
         */
        fun resolve(
            now: ZonedDateTime,
            policy: ManagedDevicePolicy,
            place: GeofencePlace? = null,
            override: ManualOverride = ManualOverride.NONE,
        ): DayPlan {
            val calendar = policy.calendar
            val today = now.toLocalDate()
            val dayOfWeek = today.dayOfWeek
            val baseBedtimeWindows = policy.effectiveBedtimeWindows(dayOfWeek)
            val hasRoutineFocus = policy.schedules.focus.isNotEmpty()
            val routineFocusToday =
                if (hasRoutineFocus) policy.effectiveFocusRoutines(dayOfWeek) else emptyList()
            val baseFocusWindows =
                if (hasRoutineFocus) {
                    routineFocusToday.flatMap { it.schedule.windowsFor(dayOfWeek) }
                } else {
                    listOfNotNull(policy.focusSchedule)
                }
            val baseFocusEnabled =
                if (hasRoutineFocus) routineFocusToday.isNotEmpty() else policy.focusLockTask
            val baseFocusPackages =
                if (hasRoutineFocus) {
                    routineFocusToday.flatMap { it.allowPackages }.toSet() + policy.focusPackages
                } else {
                    policy.focusPackages
                }

            if (override.appliesOn(today)) {
                return closed(
                    PlanSource.MANUAL_OVERRIDE,
                    baseBedtimeWindows,
                    baseFocusPackages,
                    override.kind.label,
                )
            }

            val exception = calendar?.exceptionOn(today)
            if (exception?.kind == SchoolDayKind.NO_SCHOOL || exception?.kind == SchoolDayKind.SUMMER_BREAK) {
                return closed(
                    PlanSource.CALENDAR_EXCEPTION,
                    baseBedtimeWindows,
                    baseFocusPackages,
                    exception.summary.ifBlank { "No school" },
                )
            }

            val overlay = overlayFor(policy, place)
            val earlyRelease = exception?.kind == SchoolDayKind.EARLY_RELEASE
            val earlyEnd = if (earlyRelease) calendar.earlyDismissalOn(today) else null

            if (overlay != null) {
                val windows = baseFocusWindows.mapNotNull { shorten(it, earlyEnd) }
                val overlayBedtime = overlay.bedtime?.let(::listOf) ?: baseBedtimeWindows
                val packages = overlay.focusPackages.ifEmpty { baseFocusPackages }
                return DayPlan(
                    source = PlanSource.GEOFENCE_OVERLAY,
                    bedtime = overlayBedtime.firstOrNull(),
                    focusEnabled = overlay.focus ?: baseFocusEnabled,
                    focusWindow = windows.firstOrNull(),
                    focusPackages = packages,
                    badge = place?.profile?.label,
                    calendarKind = exception?.kind,
                    bedtimeWindows = overlayBedtime,
                    focusWindows = windows,
                )
            }

            if (earlyEnd != null) {
                val windows = baseFocusWindows.mapNotNull { shorten(it, earlyEnd) }
                return DayPlan(
                    source = PlanSource.CALENDAR_EXCEPTION,
                    bedtime = baseBedtimeWindows.firstOrNull(),
                    focusEnabled = baseFocusEnabled,
                    focusWindow = windows.firstOrNull(),
                    focusPackages = baseFocusPackages,
                    badge = "School ends early",
                    calendarKind = exception?.kind,
                    bedtimeWindows = baseBedtimeWindows,
                    focusWindows = windows,
                )
            }

            return DayPlan(
                source = PlanSource.BASE_SCHEDULE,
                bedtime = baseBedtimeWindows.firstOrNull(),
                focusEnabled = baseFocusEnabled,
                focusWindow = baseFocusWindows.firstOrNull(),
                focusPackages = baseFocusPackages,
                badge = null,
                calendarKind = exception?.kind,
                bedtimeWindows = baseBedtimeWindows,
                focusWindows = baseFocusWindows,
            )
        }

        /**
         * Whether Focus Mode is running at [now].
         *
         * A closed day switches the school focus off; an early release shortens its end.
         * A policy with no focus window focused all day before this existed, and that
         * still holds — [focusEnabled] alone decides when there is no window to consult.
         */
        fun focusActive(
            now: ZonedDateTime,
            plan: DayPlan,
        ): Boolean {
            if (!plan.focusEnabled || plan.closed) return false
            val windows = plan.focusWindows.ifEmpty { listOfNotNull(plan.focusWindow) }
            if (windows.isEmpty()) return true
            return windows.any { window -> ScheduleEvaluator.isActive(now, window.start, window.end) }
        }

        /**
         * When the bedtime window active at [now] ends, or null when it is not bedtime.
         *
         * Checks both today's windows (same-day and overnight-starting-tonight) and
         * yesterday's overnight windows (still active before their morning end time), so a
         * Friday 21:00–07:00 bedtime still holds at Saturday 06:00 even when Saturday's own
         * bedtime starts at 22:30.
         */
        fun bedtimeEndMillis(
            now: ZonedDateTime,
            policy: ManagedDevicePolicy,
            plan: DayPlan,
        ): Long? {
            val todayWindows = plan.bedtimeWindows.ifEmpty { listOfNotNull(plan.bedtime) }
            val yesterdayWindows =
                if (plan.source == PlanSource.GEOFENCE_OVERLAY && plan.bedtime != null) {
                    todayWindows
                } else {
                    policy.effectiveBedtimeWindows(now.minusDays(1).dayOfWeek)
                }
            return activeWindowEndMillis(now, todayWindows, yesterdayWindows)
        }

        /**
         * When the Focus routine window active at [now] ends, or null when no scheduled
         * Focus window is currently active.
         */
        fun focusEndMillis(
            now: ZonedDateTime,
            policy: ManagedDevicePolicy,
            plan: DayPlan,
        ): Long? {
            if (plan.closed) return null
            val todayWindows =
                if (plan.focusEnabled) {
                    plan.focusWindows.ifEmpty { listOfNotNull(plan.focusWindow) }
                } else {
                    emptyList()
                }
            val yesterdayWindows =
                policy
                    .effectiveFocusRoutines(now.minusDays(1).dayOfWeek)
                    .flatMap { it.schedule.windowsFor(now.minusDays(1).dayOfWeek) }
            return activeWindowEndMillis(now, todayWindows, yesterdayWindows)
        }

        private fun activeWindowEndMillis(
            now: ZonedDateTime,
            todayWindows: List<ManagedDevicePolicy.DailyWindow>,
            yesterdayWindows: List<ManagedDevicePolicy.DailyWindow>,
        ): Long? {
            val time = now.toLocalTime()
            val today = now.toLocalDate()
            val zone = now.zone
            val ends = mutableListOf<Long>()

            todayWindows.forEach { window ->
                if (window.start == window.end) return@forEach
                if (window.start < window.end) {
                    if (time >= window.start && time < window.end) {
                        ends +=
                            today
                                .atTime(window.end)
                                .atZone(zone)
                                .toInstant()
                                .toEpochMilli()
                    }
                } else if (time >= window.start) {
                    ends +=
                        today
                            .plusDays(1)
                            .atTime(window.end)
                            .atZone(zone)
                            .toInstant()
                            .toEpochMilli()
                }
            }

            yesterdayWindows.forEach { window ->
                if (window.start > window.end && time < window.end) {
                    ends +=
                        today
                            .atTime(window.end)
                            .atZone(zone)
                            .toInstant()
                            .toEpochMilli()
                }
            }

            return ends.maxOrNull()
        }

        private fun closed(
            source: PlanSource,
            bedtimeWindows: List<ManagedDevicePolicy.DailyWindow>,
            focusPackages: Set<String>,
            badge: String,
        ): DayPlan =
            DayPlan(
                source = source,
                bedtime = bedtimeWindows.firstOrNull(),
                focusEnabled = false,
                focusWindow = null,
                focusPackages = focusPackages,
                badge = badge,
                closed = true,
                bedtimeWindows = bedtimeWindows,
                focusWindows = emptyList(),
            )

        private fun overlayFor(
            policy: ManagedDevicePolicy,
            place: GeofencePlace?,
        ): com.jeffers.phonediary.data.ProfileOverlay? {
            if (place == null) return null
            val profiles: LocationProfiles = policy.locationProfiles
            if (!profiles.enabled) return null
            return profiles.overlayFor(place.profile)
        }

        private fun shorten(
            window: ManagedDevicePolicy.DailyWindow?,
            earlyEnd: LocalTime?,
        ): ManagedDevicePolicy.DailyWindow? {
            if (window == null || earlyEnd == null) return window
            if (earlyEnd <= window.start) return window
            return if (earlyEnd < window.end) ManagedDevicePolicy.DailyWindow(window.start, earlyEnd) else window
        }
    }
}

/** Whether the imported calendar says [date] is a school day, for pages and badges. */
fun SchoolCalendar?.isSchoolDay(date: LocalDate): Boolean = this?.closedOn(date) != true

/** The profile a place switches to, or null when profiles are off for this policy. */
fun ManagedDevicePolicy.profileFor(place: GeofencePlace?): PlaceProfile? {
    if (!locationProfiles.enabled) return null
    return place?.profile
}
