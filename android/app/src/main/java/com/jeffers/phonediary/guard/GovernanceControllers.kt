package com.jeffers.phonediary.guard

import java.time.LocalTime
import java.time.ZonedDateTime

/** Pure target filtering for native suspension; no emergency route may be stranded. */
object PackageSuspensionController {
    fun safeTargets(
        candidates: Set<String>,
        phoneDiaryPackage: String,
        launcherPackage: String?,
        dialerPackages: Set<String>,
        imePackages: Set<String>,
        emergencyPackages: Set<String>,
    ): Set<String> =
        candidates -
            setOfNotNull(phoneDiaryPackage, launcherPackage).minus(emergencyPackages) -
            dialerPackages -
            imePackages -
            emergencyPackages
}

/** Pure allowlist construction for DPM lock-task mode. */
object FocusModeController {
    fun safeAllowlist(
        requested: Set<String>,
        phoneDiaryPackage: String,
        emergencyPackages: Set<String>,
    ): Set<String> = (requested + phoneDiaryPackage + emergencyPackages).filter(String::isNotBlank).toSet()
}

/** DST-safe local schedule calculations used by AlarmManager and the guard. */
object ScheduleEvaluator {
    fun isActive(
        now: ZonedDateTime,
        start: LocalTime,
        end: LocalTime,
    ): Boolean {
        if (start == end) return false
        val time = now.toLocalTime()
        return if (start < end) {
            time >= start && time < end
        } else {
            time >= start || time < end
        }
    }

    fun nextBoundary(
        now: ZonedDateTime,
        start: LocalTime,
        end: LocalTime,
    ): ZonedDateTime {
        if (start == end) return nextOccurrence(now, start)
        val active = isActive(now, start, end)
        return if (active) nextOccurrence(now, end) else nextOccurrence(now, start)
    }

    private fun nextOccurrence(
        now: ZonedDateTime,
        target: LocalTime,
    ): ZonedDateTime {
        val candidate = now.toLocalDate().atTime(target).atZone(now.zone)
        return if (candidate.isAfter(now)) candidate else candidate.plusDays(1)
    }
}
