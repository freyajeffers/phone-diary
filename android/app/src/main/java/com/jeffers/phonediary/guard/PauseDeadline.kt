package com.jeffers.phonediary.guard

import com.jeffers.phonediary.security.TrustedClock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * The two deadlines a pause carries, and the boot they were measured in.
 *
 * Wall time is what a parent asked for ("until 10:30"); elapsed time is what the
 * phone can measure without trusting its own clock. Which one decides is not a
 * policy decision — [TrustedClock] already knows whether the elapsed measurement
 * is anchored to this boot — so this type only holds the facts and asks.
 */
data class PauseDeadline(
    val untilWall: Long,
    val untilElapsed: Long,
    val boot: Long,
) {
    fun active(clock: TrustedClock): Boolean =
        clock.pauseActive(
            untilElapsed = untilElapsed,
            untilWall = untilWall,
            savedBoot = boot,
        )

    /**
     * When the pause ends, as a clock time the child can read off the phone in her hand:
     * "3:15 PM". Rendered from the wall deadline because that is the moment the parent
     * asked for — the elapsed deadline exists to survive a clock change, not to be shown.
     */
    fun endText(
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String = endTimeText(untilWall, zone, locale)

    companion object {
        /**
         * The formatting rule itself, for callers that carry only the deadline instant
         * (the block screen receives it as an intent extra).
         *
         * The zone is the phone's, not the server's: a parent in another timezone reads
         * the portal, but the child reads the phone, and the two must not disagree about
         * when the app comes back.
         */
        internal fun endTimeText(
            untilWallMillis: Long,
            zone: ZoneId,
            locale: Locale,
        ): String =
            DateTimeFormatter
                .ofLocalizedTime(FormatStyle.SHORT)
                .withLocale(locale)
                .format(Instant.ofEpochMilli(untilWallMillis).atZone(zone))
                // ICU 72+ separates the time from "AM"/"PM" with a narrow no-break space,
                // and Android 14+ formats through it. The same instant must read the same on
                // the phone and in this repository's JVM tests, so the two exotic spaces
                // become the plain one a child can also search for.
                .replace('\u202F', ' ')
                .replace('\u00A0', ' ')
    }
}
