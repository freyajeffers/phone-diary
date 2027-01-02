package com.jeffers.phonediary.guard

import androidx.annotation.StringRes
import com.jeffers.phonediary.data.ManagedDevicePolicy
import java.time.ZonedDateTime
import com.jeffers.phonediary.guard.R as GuardR

/**
 * Why an app is blocked — the four causes this phone actually enforces.
 *
 * The screen used to say "Time's up for $appLabel" for every block, which is only true for
 * one of the four. A parent who paused the phone did not run out of a budget; an app set to
 * always blocked never had one to begin with; and bedtime is a household routine, not a
 * limit that was spent. A child who is told the wrong reason learns that the screen's words
 * are decoration, so each cause carries its own badge, its own headline and its own
 * explanation, and the words are chosen here rather than inside the composable.
 *
 * [allowsTimeRequest] is part of the cause rather than a separate flag: asking for fifteen
 * more minutes makes sense under a daily limit and nowhere else. During bedtime it would
 * open a late-night negotiation; during a pause it would contradict a decision a parent
 * just made by hand; on an always-blocked app it would promise time the rules do not
 * measure. The screen hides the ask entirely for those three, which is why a cause that
 * cannot be asked about is not merely disabled but absent.
 */
enum class BlockCause(
    val wireValue: String,
    val badgeLabel: String,
    @StringRes val badgeLabelRes: Int,
    val allowsTimeRequest: Boolean,
) {
    DAILY_LIMIT(
        wireValue = "daily_limit",
        badgeLabel = "Daily limit",
        badgeLabelRes = GuardR.string.block_cause_daily_limit,
        allowsTimeRequest = true,
    ),
    BEDTIME_DOWNTIME(
        wireValue = "bedtime_downtime",
        badgeLabel = "Bedtime",
        badgeLabelRes = GuardR.string.block_cause_bedtime_downtime,
        allowsTimeRequest = false,
    ),
    PARENT_PAUSE(
        wireValue = "parent_pause",
        badgeLabel = "Paused by parent",
        badgeLabelRes = GuardR.string.block_cause_parent_pause,
        allowsTimeRequest = false,
    ),
    ALWAYS_BLOCKED(
        wireValue = "always_blocked",
        badgeLabel = "Not available",
        badgeLabelRes = GuardR.string.block_cause_always_blocked,
        allowsTimeRequest = false,
    ),
    ;

    companion object {
        /**
         * The cause an intent names, or the best reading of an intent that names none.
         *
         * The guard writes [wireValue] on every block it launches. The fallbacks exist for
         * an intent from an older build (or a test): a pause is checked first because a
         * pause is the one cause that also arrives with a zero budget, and a zero budget
         * that is not a pause can only be an app the rules forbid outright.
         */
        fun resolve(
            wireValue: String?,
            paused: Boolean,
            budgetSeconds: Int,
        ): BlockCause {
            entries.firstOrNull { it.wireValue == wireValue }?.let { return it }
            return when {
                paused -> PARENT_PAUSE
                budgetSeconds <= 0 -> ALWAYS_BLOCKED
                else -> DAILY_LIMIT
            }
        }

        /**
         * When the bedtime window that is active at [now] ends, or null when it is not
         * bedtime.
         *
         * The deadline is computed rather than stored because a window repeats: a bedtime
         * of 21:00–07:00 that has an active end of "tomorrow at 7" is the same policy every
         * night, and a stored instant would be wrong the second night. [ScheduleEvaluator]
         * already owns both halves of that arithmetic — whether the window is open, and the
         * next boundary it turns over — so this only binds them together.
         */
        fun bedtimeEndMillis(
            now: ZonedDateTime,
            window: ManagedDevicePolicy.DailyWindow?,
        ): Long? {
            window ?: return null
            if (!ScheduleEvaluator.isActive(now, window.start, window.end)) return null
            return ScheduleEvaluator.nextBoundary(now, window.start, window.end).toInstant().toEpochMilli()
        }
    }
}
