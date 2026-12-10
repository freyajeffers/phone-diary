package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.SchoolCalendar
import com.jeffers.phonediary.data.SchoolDayKind
import com.jeffers.phonediary.data.SchoolException
import com.jeffers.phonediary.data.StudyPreset
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class StudyPresetComposerTest {
    private val zone = ZoneId.of("America/Los_Angeles")

    private fun at(
        hour: Int,
        minute: Int = 0,
        date: String = "2026-11-25",
    ): ZonedDateTime = LocalDate.parse(date).atTime(hour, minute).atZone(zone)

    private val weekdays = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)

    private val preset =
        StudyPreset(
            id = "homework",
            label = "Homework",
            days = weekdays,
            start = LocalTime.of(16, 0),
            end = LocalTime.of(17, 30),
            packages = setOf("com.android.calculator2"),
            cameraPaused = true,
        )

    private val policy = ManagedDevicePolicy(studyPresets = listOf(preset))

    @Test
    fun `a preset composes inside its window with its own allowlist`() {
        val window = StudyPresetComposer.active(at(16, 30), policy)
        assertNotNull(window)
        assertEquals("Homework", window!!.badge)
        assertEquals(setOf("com.android.calculator2"), window.allow)
        assertTrue(window.cameraPaused)
        assertEquals(at(17, 30), window.until)
    }

    @Test
    fun `a preset is not active before or after its window`() {
        assertNull(StudyPresetComposer.active(at(15, 59), policy))
        assertNull(StudyPresetComposer.active(at(17, 30), policy))
    }

    @Test
    fun `a window that ends before it starts runs past midnight`() {
        val night = preset.copy(id = "night", start = LocalTime.of(22, 0), end = LocalTime.of(1, 0))
        val nightPolicy = ManagedDevicePolicy(studyPresets = listOf(night))
        assertNotNull(StudyPresetComposer.active(at(23), nightPolicy))
        // The part after midnight belongs to the same night.
        assertNotNull(StudyPresetComposer.active(at(0, 30, "2026-11-26"), nightPolicy))
        assertNull(StudyPresetComposer.active(at(2), nightPolicy))
    }

    @Test
    fun `the exit is always the window's own end, not a countdown`() {
        val window = StudyPresetComposer.active(at(16, 30), policy)!!
        assertEquals(at(17, 30), StudyPresetComposer.exitAt(window))
        assertEquals(60, window.remainingMinutes(at(16, 30)))
    }

    @Test
    fun `a school-day preset skips an imported holiday`() {
        val day = LocalDate.parse("2026-11-25")
        val calendar =
            SchoolCalendar(exceptions = listOf(SchoolException(SchoolDayKind.NO_SCHOOL, day, day)))
        val schoolOnly = preset.copy(schoolDaysOnly = true)
        val holidayPolicy = ManagedDevicePolicy(studyPresets = listOf(schoolOnly), calendar = calendar)
        assertNull(StudyPresetComposer.active(at(16, 30), holidayPolicy))
        // The same preset still runs on an ordinary Wednesday.
        assertNotNull(StudyPresetComposer.active(at(16, 30, "2026-11-18"), holidayPolicy))
    }

    @Test
    fun `a preset for other days does not run today`() {
        val weekendOnly = preset.copy(days = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY))
        val weekendPolicy = ManagedDevicePolicy(studyPresets = listOf(weekendOnly))
        assertNull(StudyPresetComposer.active(at(16, 30), weekendPolicy))
        assertNotNull(StudyPresetComposer.active(at(16, 30, "2026-11-28"), weekendPolicy))
    }

    @Test
    fun `the coordinator learns the next end, including tomorrow's window`() {
        val end = StudyPresetComposer.endsWithin(at(9), policy)
        assertEquals(at(17, 30), end)
    }

    @Test
    fun `two overlapping presets resolve to the first one written`() {
        val second = preset.copy(id = "reading", label = "Reading")
        val both = ManagedDevicePolicy(studyPresets = listOf(preset, second))
        assertEquals("Homework", StudyPresetComposer.active(at(16, 30), both)?.badge)
    }

    @Test
    fun `the parser keeps only the presets it can run`() {
        val parsed =
            StudyPreset.fromElement(
                Json.parseToJsonElement(
                    """[
                       {"id":"homework","label":"Homework","days":["MO","WE"],"start":"16:00","end":"17:30",
                        "packages":["com.android.calculator2"],"camera_paused":true,"school_days_only":true},
                       {"id":"bad","days":["FUNDAY"],"start":"16:00","end":"17:30"},
                       {"id":"","days":["MO"],"start":"16:00","end":"17:30"},
                       {"id":"same","days":["MO"],"start":"16:00","end":"16:00"},
                       {"id":"late","label":"Late","days":["MO"],"start":"22:00","end":"23:00"}
                     ]""",
                ),
            )
        assertEquals(listOf("homework", "late"), parsed.map(StudyPreset::id))
        assertTrue(parsed.first().cameraPaused)
        assertTrue(parsed.first().schoolDaysOnly)
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), parsed.first().days)
    }

    @Test
    fun `a preset with no packages still composes`() {
        val bare = preset.copy(packages = emptySet())
        val window = StudyPresetComposer.active(at(16, 30), ManagedDevicePolicy(studyPresets = listOf(bare)))
        assertNotNull(window)
        assertTrue(window!!.allow.isEmpty())
        assertTrue(window.cameraPaused)
    }
}
