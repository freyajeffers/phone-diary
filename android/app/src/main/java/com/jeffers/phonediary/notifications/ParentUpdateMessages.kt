package com.jeffers.phonediary.notifications

import com.jeffers.phonediary.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * What the child is told when a parent changes something from the portal.
 *
 * The words live apart from the posting machinery because a notice that says
 * "3:15 PM" when the parent meant tomorrow is worse than no notice at all: it is a
 * promise the phone then breaks. Every string here is built from values already in
 * hand — an app name, a minute count, a deadline — so a unit test can read exactly
 * what the child would read without an Android runtime.
 */
data class ParentUpdateMessage(
    val notificationId: Int,
    val title: String,
    val text: String,
    val detail: String,
    val iconRes: Int,
)

object ParentUpdateMessages {
    /** A grant is for today only, so the notice says "today" rather than a date. */
    fun bonus(
        appName: String,
        minutes: Int,
    ): ParentUpdateMessage {
        val granted = minutesLabel(minutes)
        return ParentUpdateMessage(
            notificationId = ParentUpdateNotifier.NOTIFICATION_ID_BONUS,
            title = "Extra time added",
            text = "$granted more on $appName today.",
            detail = "A parent added $granted to $appName for today. It is already applied.",
            iconRes = R.drawable.ic_stat_limit,
        )
    }

    /**
     * @return `null` when the deadline has already passed. A pause that is over the
     *   moment it arrives is not a pause, and announcing one would send the child
     *   looking for a restriction that is not there.
     */
    fun pause(
        untilMillis: Long,
        nowMillis: Long,
        zone: ZoneId,
        locale: Locale,
    ): ParentUpdateMessage? {
        if (untilMillis <= nowMillis) return null
        val until = deadline(untilMillis, nowMillis, zone, locale)
        return ParentUpdateMessage(
            notificationId = ParentUpdateNotifier.NOTIFICATION_ID_PAUSE,
            title = "Screen time is paused",
            text = "Limits are paused until $until. Emergency calls still work.",
            detail = "A parent paused time limits until $until. They come back on their own.",
            iconRes = R.drawable.ic_stat_paused,
        )
    }

    fun resume(): ParentUpdateMessage =
        ParentUpdateMessage(
            notificationId = ParentUpdateNotifier.NOTIFICATION_ID_RESUME,
            title = "Screen time is back on",
            text = "Limits apply again, starting now.",
            detail = "A parent ended the pause. Time limits apply again.",
            iconRes = R.drawable.ic_stat_limit,
        )

    internal fun minutesLabel(minutes: Int): String = if (minutes == 1) "1 minute" else "$minutes minutes"

    /**
     * "3:15 PM", "tomorrow at 3:15 PM", or a dated form for anything further out —
     * a bare clock time on a deadline past midnight would name the wrong day.
     */
    internal fun deadline(
        untilMillis: Long,
        nowMillis: Long,
        zone: ZoneId,
        locale: Locale,
    ): String {
        val until = Instant.ofEpochMilli(untilMillis).atZone(zone)
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val time =
            DateTimeFormatter
                .ofLocalizedTime(FormatStyle.SHORT)
                .withLocale(locale)
                .format(until)
        return when {
            until.toLocalDate() == today -> time
            until.toLocalDate() == today.plusDays(1) -> "tomorrow at $time"
            else -> {
                val date =
                    DateTimeFormatter
                        .ofLocalizedDate(FormatStyle.MEDIUM)
                        .withLocale(locale)
                        .format(until)
                "$date at $time"
            }
        }
    }
}
