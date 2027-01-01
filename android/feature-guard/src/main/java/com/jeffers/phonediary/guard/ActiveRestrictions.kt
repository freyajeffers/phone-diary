package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.GeofencePlace
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.ui.LocaleTime
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Device-wide restrictions currently in force on the child's phone: a parent pause, a
 * bedtime quiet-hours window, and Focus Mode (scheduled, all-day, or a study preset).
 *
 * Resolved from the same pure rules the guard enforces ([PauseDeadline], [DayPlan],
 * [BlockCause], and [DeviceOwnerRuntimePolicy]), so the Home card and the block screen
 * always agree on what is active and when it ends.
 */
data class ActiveRestrictions(
    val pauseUntilText: String? = null,
    val bedtimeUntilText: String? = null,
    val focusActive: Boolean = false,
    val focusUntilText: String? = null,
) {
    val hasAny: Boolean
        get() = pauseUntilText != null || bedtimeUntilText != null || focusActive

    companion object {
        fun resolve(
            now: ZonedDateTime,
            policy: ManagedDevicePolicy?,
            pauseDeadline: PauseDeadline?,
            place: GeofencePlace? = null,
            override: ManualOverride = ManualOverride.NONE,
            locale: Locale = Locale.getDefault(),
        ): ActiveRestrictions {
            val zone = now.zone
            val pauseUntilText = pauseDeadline?.endText(zone = zone, locale = locale)
            if (policy == null) {
                return ActiveRestrictions(pauseUntilText = pauseUntilText)
            }
            val plan = DayPlan.resolve(now, policy, place, override)
            val bedtimeUntilText =
                BlockCause
                    .bedtimeEndMillis(now, plan.bedtime)
                    ?.let { endMillis -> LocaleTime.short(endMillis, zone = zone, locale = locale) }
            val focusActive = DeviceOwnerRuntimePolicy.focusIsActive(now, policy, place, override)
            val focusUntilText =
                if (focusActive) {
                    focusEndMillis(now, policy, plan)?.let { endMillis ->
                        LocaleTime.short(endMillis, zone = zone, locale = locale)
                    }
                } else {
                    null
                }
            return ActiveRestrictions(
                pauseUntilText = pauseUntilText,
                bedtimeUntilText = bedtimeUntilText,
                focusActive = focusActive,
                focusUntilText = focusUntilText,
            )
        }

        private fun focusEndMillis(
            now: ZonedDateTime,
            policy: ManagedDevicePolicy,
            plan: DayPlan,
        ): Long? {
            if (DayPlan.focusActive(now, plan)) {
                val window = plan.focusWindow ?: return null
                return BlockCause.bedtimeEndMillis(now, window)
            }
            return StudyPresetComposer
                .active(now, policy)
                ?.until
                ?.toInstant()
                ?.toEpochMilli()
        }
    }
}
