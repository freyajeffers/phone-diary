package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.SchoolCalendar
import com.jeffers.phonediary.data.StudyPreset
import java.time.ZonedDateTime

/**
 * A study session that is running now: which preset, for how long, and what it allows.
 *
 * [until] is never null and is computed from the preset's own end, not from a countdown
 * started when the session opened. A phone that reboots mid-session, or whose clock is
 * corrected, still leaves Lock Task at the wall-clock end the parent chose.
 */
data class StudyWindow(
    val preset: StudyPreset,
    val from: ZonedDateTime,
    val until: ZonedDateTime,
    val allow: Set<String>,
    val cameraPaused: Boolean,
) {
    fun activeAt(now: ZonedDateTime): Boolean = !now.isBefore(from) && now.isBefore(until)

    fun remainingMinutes(now: ZonedDateTime): Long =
        if (!activeAt(now)) 0 else (until.toInstant().toEpochMilli() - now.toInstant().toEpochMilli()) / 60_000

    /** The badge a child reads: the preset's own name, not an invented one. */
    val badge: String get() = preset.label
}

/**
 * Composes a study session out of Focus Mode, a camera pause and the tools a child needs.
 *
 * The composition is a decision, not a service: it answers "what would apply now" and
 * leaves starting Lock Task to the Activity and pausing the camera to the guard, because
 * both of those are lifecycle operations this module cannot perform. Everything that can
 * be got wrong — the allowlist, the end of the window, whether the preset runs today — is
 * decided here where it can be tested without a device.
 */
object StudyPresetComposer {
    /**
     * The session running at [now], or null.
     *
     * A preset only composes while its window is open and, for a school-day preset, only
     * when the imported calendar does not make today a holiday. Presets are consulted in
     * the order the policy lists them, so a family that writes two overlapping windows
     * gets the first one they wrote rather than an arbitrary one.
     */
    fun active(
        now: ZonedDateTime,
        policy: ManagedDevicePolicy,
        calendar: SchoolCalendar? = policy.calendar,
    ): StudyWindow? =
        policy.studyPresets
            .asSequence()
            .filter { preset -> preset.activeAt(now, calendar) }
            .mapNotNull { preset -> window(now, preset, calendar) }
            .firstOrNull()

    /** Every session that ends today, for the alarm the coordinator re-arms. */
    fun endsWithin(
        now: ZonedDateTime,
        policy: ManagedDevicePolicy,
        calendar: SchoolCalendar? = policy.calendar,
    ): ZonedDateTime? =
        policy.studyPresets
            .mapNotNull { preset -> preset.endAfter(now, calendar) }
            .filter { end -> end.isAfter(now) }
            .minOrNull()

    private fun window(
        now: ZonedDateTime,
        preset: StudyPreset,
        calendar: SchoolCalendar?,
    ): StudyWindow? {
        val span = preset.windowFor(now, calendar) ?: return null
        return StudyWindow(
            preset = preset,
            from = span.first,
            until = span.second,
            allow = allowlist(preset),
            cameraPaused = preset.cameraPaused,
        )
    }

    /**
     * The packages a session leaves usable.
     *
     * Phone Diary itself is always allowed — a child must be able to see the limits that
     * apply and ask for help — and every configured package is kept verbatim. The list is
     * deliberately not intersected with an emergency set here: [FocusModeController]
     * already folds the dialer and emergency packages into a Lock Task allowlist, and
     * duplicating that rule in two places is how one of them goes stale.
     */
    fun allowlist(preset: StudyPreset): Set<String> = preset.packages.filter(String::isNotBlank).toSet()

    /** The instant Lock Task must be released, which is the window's own end. */
    fun exitAt(window: StudyWindow): ZonedDateTime = window.until
}
