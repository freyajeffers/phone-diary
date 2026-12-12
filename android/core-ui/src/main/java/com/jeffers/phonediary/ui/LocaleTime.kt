package com.jeffers.phonediary.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Clock times as the reader's language writes them.
 *
 * A `SimpleDateFormat("HH:mm")` is a decision smuggled into a format mask: it says this
 * product is read by someone who counts to twenty-four and puts the hour first. That is
 * false for most of the world — including the Spanish this build now ships — so the pattern
 * is replaced by the locale's own short time style, which is where a 12/24-hour preference
 * actually lives.
 *
 * One home, because the deadline renderers in two modules must agree: a pause notice on the
 * block screen and a pause notice in the notification tray that disagreed about "3:15 PM"
 * would be two answers to one question.
 */
object LocaleTime {
    /**
     * `3:15 PM` in `en-US`, `15:15` in `es-ES`, `٣:١٥ م` in Arabic — from the locale, never
     * from a mask.
     *
     * The zone is the phone's unless a caller knows better: a parent in another timezone
     * reads the portal, but the child reads the phone.
     */
    fun short(
        millis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String =
        DateTimeFormatter
            .ofLocalizedTime(FormatStyle.SHORT)
            .withLocale(locale)
            .format(Instant.ofEpochMilli(millis).atZone(zone))
            // ICU 72+ separates the time from "AM"/"PM" with a narrow no-break space, and
            // Android 14+ formats through it. The same instant must read the same on the
            // phone and in this repository's JVM tests, so the two exotic spaces become the
            // plain one a person can also search for.
            .replace('\u202F', ' ')
            .replace('\u00A0', ' ')
}
