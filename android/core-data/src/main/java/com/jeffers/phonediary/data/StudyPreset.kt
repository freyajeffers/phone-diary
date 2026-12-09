package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * A study window a parent configured: Focus Mode, a paused camera and the few tools a
 * child actually needs, for a bounded hour.
 *
 * The preset is deliberately a *window*, not a switch. Every preset has a start and an
 * end, and the end is the guarantee: a composition that could outlive its window would be
 * a lock with no key, and a child who cannot leave a study session at dinner time has no
 * reason to trust the next one.
 *
 * `schoolDaysOnly` is what ties a preset to the imported calendar: a homework window that
 * only runs on school days skips holidays and the whole of summer without the parent
 * touching it again.
 */
data class StudyPreset(
    val id: String,
    val label: String,
    val days: Set<DayOfWeek>,
    val start: LocalTime,
    val end: LocalTime,
    val packages: Set<String>,
    val cameraPaused: Boolean = false,
    val schoolDaysOnly: Boolean = false,
) {
    /** True when this preset runs on [date]; a closed school day defeats a school-day preset. */
    fun runsOn(
        date: java.time.LocalDate,
        calendar: SchoolCalendar?,
    ): Boolean {
        if (date.dayOfWeek !in days) return false
        if (schoolDaysOnly && calendar?.closedOn(date) == true) return false
        return true
    }

    /**
     * Whether [now] falls inside this preset's window.
     *
     * A window that wraps midnight (22:00–01:00) is treated as two days: the part after
     * midnight belongs to the previous day's preset, which is why the check looks at both
     * today and yesterday rather than comparing clock times alone.
     */
    fun activeAt(
        now: ZonedDateTime,
        calendar: SchoolCalendar?,
    ): Boolean = windowFor(now, calendar) != null

    /** The last instant of this preset's current or next run, or null when it never runs. */
    fun endAfter(
        now: ZonedDateTime,
        calendar: SchoolCalendar?,
    ): ZonedDateTime? = (windowFor(now, calendar) ?: nextWindow(now, calendar))?.second

    /** `start` and `end` of the run covering [now], if one does. */
    fun windowFor(
        now: ZonedDateTime,
        calendar: SchoolCalendar?,
    ): Pair<ZonedDateTime, ZonedDateTime>? {
        val today = now.toLocalDate()
        for (date in listOf(today.minusDays(1), today)) {
            if (!runsOn(date, calendar)) continue
            val from = date.atTime(start).atZone(now.zone)
            val until = date.plusDays(if (end > start) 0 else 1).atTime(end).atZone(now.zone)
            if (!now.isBefore(from) && now.isBefore(until)) return from to until
        }
        return null
    }

    private fun nextWindow(
        now: ZonedDateTime,
        calendar: SchoolCalendar?,
    ): Pair<ZonedDateTime, ZonedDateTime>? =
        (0..14)
            .asSequence()
            .map { offset -> now.toLocalDate().plusDays(offset.toLong()) }
            .filter { date -> runsOn(date, calendar) }
            .map { date ->
                val from = date.atTime(start).atZone(now.zone)
                val until = date.plusDays(if (end > start) 0 else 1).atTime(end).atZone(now.zone)
                from to until
            }.firstOrNull { (from, until) -> until.isAfter(now) && from.isAfter(now) }

    /** How long the window runs, for the badge the child reads. */
    val duration: Duration
        get() {
            if (end > start) return Duration.between(start, end)
            return Duration.ofDays(1).minus(Duration.between(end, start))
        }

    companion object {
        const val MAX_PRESETS: Int = 8

        /** The days a preset may name, as the portal's RFC 5545 two-letter codes. */
        private val DAYS =
            mapOf(
                "MO" to DayOfWeek.MONDAY,
                "TU" to DayOfWeek.TUESDAY,
                "WE" to DayOfWeek.WEDNESDAY,
                "TH" to DayOfWeek.THURSDAY,
                "FR" to DayOfWeek.FRIDAY,
                "SA" to DayOfWeek.SATURDAY,
                "SU" to DayOfWeek.SUNDAY,
            )

        fun fromElement(element: JsonElement?): List<StudyPreset> =
            (element as? JsonArray)
                .orEmpty()
                .mapNotNull { row -> preset(row as? JsonObject) }
                .distinctBy(StudyPreset::id)
                .take(MAX_PRESETS)

        private fun preset(row: JsonObject?): StudyPreset? {
            if (row == null) return null
            val id = row.string("id")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 32 } ?: return null
            val start = row.string("start")?.let(::clock) ?: return null
            val end = row.string("end")?.let(::clock) ?: return null
            if (start == end) return null
            val days =
                (row["days"] as? JsonArray)
                    .orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase() }
                    .mapNotNull(DAYS::get)
                    .toSet()
            if (days.isEmpty()) return null
            val packages =
                (row["packages"] as? JsonArray)
                    .orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                    .filter(::looksLikePackage)
                    .toSet()
            val rawLabel = row.string("label")?.trim()
            val described = rawLabel?.take(40).orEmpty()
            return StudyPreset(
                id = id,
                label = described.ifEmpty { "Study time" },
                days = days,
                start = start,
                end = end,
                packages = packages,
                cameraPaused = row.string("camera_paused")?.lowercase() == "true",
                schoolDaysOnly = row.string("school_days_only")?.lowercase() == "true",
            )
        }

        private fun clock(value: String): LocalTime? = runCatching { LocalTime.parse(value.trim()) }.getOrNull()

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun looksLikePackage(value: String): Boolean {
            val pattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+")
            return pattern.matches(value)
        }
    }
}
