package com.jeffers.phonediary.ui

import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Clock times and dates as the reader's language writes them.
 *
 * A `SimpleDateFormat("HH:mm")` is a decision smuggled into a format mask: it says this
 * product is read by someone who counts to twenty-four and puts the hour first. That is
 * false for most of the world — including the Spanish this build now ships — so the pattern
 * is replaced by the locale's own localized date and time styles, which is where 12/24-hour
 * and date-order preferences actually live.
 *
 * One home, because the deadline and status renderers across modules must agree: a pause
 * notice on the block screen and a pause notice in the notification tray that disagreed about
 * "3:15 PM" would be two answers to one question.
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
        normalizeSpaces(
            DateTimeFormatter
                .ofLocalizedTime(FormatStyle.SHORT)
                .withLocale(locale)
                .format(Instant.ofEpochMilli(millis).atZone(zone)),
        )

    /**
     * A localized date and time using medium date + short time style, e.g.
     * `Dec 6, 2026, 3:15 PM` in `en-US` or `6 dic 2026, 15:15` in `es-ES`.
     */
    fun shortDateTime(
        millis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String =
        normalizeSpaces(
            DateTimeFormatter
                .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                .withLocale(locale)
                .format(Instant.ofEpochMilli(millis).atZone(zone)),
        )

    /**
     * A localized calendar date using medium date style, e.g.
     * `Jun 1, 2031` in `en-US` or `1 jun 2031` in `es-ES`.
     */
    fun shortDate(
        date: LocalDate,
        locale: Locale = Locale.getDefault(),
    ): String =
        normalizeSpaces(
            DateTimeFormatter
                .ofLocalizedDate(FormatStyle.MEDIUM)
                .withLocale(locale)
                .format(date),
        )

    /**
     * Safely parses an ISO-8601 timestamp (`Instant` or `OffsetDateTime`) or calendar date
     * (`LocalDate`) and formats it in the device locale. Returns [raw] unchanged if blank or
     * unparseable so callers never crash on unexpected server strings.
     */
    fun formatIsoTimestamp(
        raw: String,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return raw
        val instant =
            runCatching { Instant.parse(trimmed) }.getOrNull()
                ?: runCatching { OffsetDateTime.parse(trimmed).toInstant() }.getOrNull()
        if (instant != null) {
            return shortDateTime(instant.toEpochMilli(), zone, locale)
        }
        val date = runCatching { LocalDate.parse(trimmed) }.getOrNull()
        if (date != null) {
            return shortDate(date, locale)
        }
        return raw
    }

    // ICU 72+ separates the time from "AM"/"PM" with a narrow no-break space, and
    // Android 14+ formats through it. The same instant must read the same on the
    // phone and in this repository's JVM tests, so the two exotic spaces become the
    // plain one a person can also search for.
    private fun normalizeSpaces(text: String): String =
        text
            .replace('\u202F', ' ')
            .replace('\u00A0', ' ')
}
