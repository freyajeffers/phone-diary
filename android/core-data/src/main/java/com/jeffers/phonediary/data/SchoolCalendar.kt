package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalDate
import java.time.LocalTime

/**
 * The school calendar a parent imported, as the signed policy carries it.
 *
 * The portal reduces a district .ics to date ranges before signing, so the phone only has
 * to answer one question: is this date a school day, and if it is shortened, when does it
 * end? Nothing here reads a network calendar, and nothing here invents a date the
 * document did not name — an unrecognised row is dropped rather than guessed at.
 *
 * The kinds and their precedence are fixed by the portal's `EXCEPTION_KINDS` order: an
 * early release is a school day that ends early, so it must win over a closure the same
 * district also published for that day.
 */
data class SchoolCalendar(
    val earlyReleaseEnd: LocalTime? = null,
    val exceptions: List<SchoolException> = emptyList(),
) {
    /** The exception governing [date], by [SchoolDayKind] order; null on an ordinary day. */
    fun exceptionOn(date: LocalDate): SchoolException? =
        SchoolDayKind.entries
            .asSequence()
            .mapNotNull { kind -> exceptions.firstOrNull { it.kind == kind && it.covers(date) } }
            .firstOrNull()

    /**
     * When school ends on [date] if it ends early, or null for an ordinary or closed day.
     *
     * The day's own dismissal time wins; the calendar's family-level default is next; null
     * means "the normal end of the school day", which a caller reads as "do not shorten".
     */
    fun earlyDismissalOn(date: LocalDate): LocalTime? {
        val exception = exceptionOn(date) ?: return null
        if (exception.kind != SchoolDayKind.EARLY_RELEASE) return null
        return exception.endTime ?: earlyReleaseEnd
    }

    /** True when [date] is a day the phone should not treat as a school day at all. */
    fun closedOn(date: LocalDate): Boolean = exceptionOn(date)?.kind?.let { it != SchoolDayKind.EARLY_RELEASE } == true

    companion object {
        /**
         * Read the signed `device_owner.calendar` block.
         *
         * A missing or malformed block reads as "no calendar" rather than throwing: an
         * older policy, or one edited by hand, must not stop the guard from running. The
         * same closed-shape discipline as the portal's `storedCalendar` applies — keys the
         * phone does not understand are ignored, and rows without a readable range are
         * dropped.
         */
        fun fromElement(element: JsonElement?): SchoolCalendar? {
            val root = element as? JsonObject ?: return null
            val rows = root["exceptions"] as? JsonArray ?: return null
            val exceptions =
                rows
                    .mapNotNull { row -> exception(row as? JsonObject) }
                    .sortedWith(compareBy({ it.start }, { it.kind.ordinal }))
            return SchoolCalendar(
                earlyReleaseEnd = clock(root.string("early_release_end")),
                exceptions = exceptions,
            )
        }

        private fun exception(row: JsonObject?): SchoolException? {
            if (row == null) return null
            val kind = SchoolDayKind.fromWire(row.string("kind")) ?: return null
            val start = date(row.string("start")) ?: return null
            val end = date(row.string("end")) ?: start
            if (end.isBefore(start)) return null
            return SchoolException(
                kind = kind,
                start = start,
                end = end,
                startTime = clock(row.string("start_time")),
                endTime = clock(row.string("end_time")),
                summary = row.string("summary")?.take(80).orEmpty(),
            )
        }

        private fun date(value: String?): LocalDate? {
            val text = value?.trim() ?: return null
            return runCatching { LocalDate.parse(text) }.getOrNull()
        }

        private fun clock(value: String?): LocalTime? {
            val text = value?.trim() ?: return null
            return runCatching { LocalTime.parse(text) }.getOrNull()
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}

/** The closed set of calendar exception kinds, most specific first. */
enum class SchoolDayKind(
    val wire: String,
) {
    EARLY_RELEASE("early_release"),
    SUMMER_BREAK("summer_break"),
    NO_SCHOOL("no_school"),
    ;

    companion object {
        fun fromWire(value: String?): SchoolDayKind? = entries.firstOrNull { it.wire == value?.trim() }
    }
}

/** One date range in a school calendar, inclusive at both ends. */
data class SchoolException(
    val kind: SchoolDayKind,
    val start: LocalDate,
    val end: LocalDate,
    val startTime: LocalTime? = null,
    val endTime: LocalTime? = null,
    val summary: String = "",
) {
    fun covers(date: LocalDate): Boolean = !date.isBefore(start) && !date.isAfter(end)
}
