package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SchoolCalendarTest {
    private fun calendar(json: String): SchoolCalendar? = SchoolCalendar.fromElement(Json.parseToJsonElement(json))

    @Test
    fun `a district holiday closes the day it names`() {
        val calendar =
            calendar(
                """{"v":1,"early_release_end":null,"exceptions":[
                   {"kind":"no_school","start":"2026-11-26","end":"2026-11-27",
                    "start_time":null,"end_time":null,"summary":"Thanksgiving"}]}""",
            )
        assertTrue(calendar!!.closedOn(LocalDate.parse("2026-11-26")))
        assertTrue(calendar.closedOn(LocalDate.parse("2026-11-27")))
        assertFalse(calendar.closedOn(LocalDate.parse("2026-11-25")))
    }

    @Test
    fun `an early release is a school day with a dismissal time`() {
        val calendar =
            calendar(
                """{"exceptions":[{"kind":"early_release","start":"2026-11-25","end":"2026-11-25",
                   "start_time":"11:30","end_time":"12:30","summary":"Early Release"}]}""",
            )
        val day = LocalDate.parse("2026-11-25")
        assertFalse(calendar!!.closedOn(day))
        assertEquals(java.time.LocalTime.of(12, 30), calendar.earlyDismissalOn(day))
    }

    @Test
    fun `an early release without its own time falls back to the calendar default`() {
        val calendar =
            calendar(
                """{"early_release_end":"12:00","exceptions":[
                   {"kind":"early_release","start":"2026-11-25","end":"2026-11-25"}]}""",
            )
        assertEquals(java.time.LocalTime.of(12, 0), calendar!!.earlyDismissalOn(LocalDate.parse("2026-11-25")))
    }

    @Test
    fun `an early release outranks a closure on the same day`() {
        val calendar =
            calendar(
                """{"exceptions":[
                   {"kind":"no_school","start":"2026-11-25","end":"2026-11-25","summary":"Closed"},
                   {"kind":"early_release","start":"2026-11-25","end":"2026-11-25","end_time":"12:30"}]}""",
            )
        val day = LocalDate.parse("2026-11-25")
        assertEquals(SchoolDayKind.EARLY_RELEASE, calendar!!.exceptionOn(day)?.kind)
        assertFalse(calendar.closedOn(day))
    }

    @Test
    fun `a long break is a summer break, and a summer break closes the day`() {
        val calendar =
            calendar(
                """{"exceptions":[{"kind":"summer_break","start":"2026-06-10","end":"2026-08-18",
                   "summary":"Summer Break"}]}""",
            )
        assertEquals(SchoolDayKind.SUMMER_BREAK, calendar!!.exceptionOn(LocalDate.parse("2026-07-04"))?.kind)
        assertTrue(calendar.closedOn(LocalDate.parse("2026-07-04")))
    }

    @Test
    fun `an unknown kind or an unreadable date is dropped, not guessed at`() {
        val calendar =
            calendar(
                """{"exceptions":[
                   {"kind":"snow_delay","start":"2026-01-05","end":"2026-01-05"},
                   {"kind":"no_school","start":"2026-02-30","end":"2026-02-30"},
                   {"kind":"no_school","start":"2026-01-06","end":"2026-01-01"},
                   {"kind":"no_school","start":"2026-01-07","end":"2026-01-07"}]}""",
            )
        assertEquals(1, calendar!!.exceptions.size)
        assertNull(calendar.exceptionOn(LocalDate.parse("2026-01-05")))
    }

    @Test
    fun `a policy with no calendar block reads as no calendar`() {
        assertNull(SchoolCalendar.fromElement(null))
        assertNull(calendar("""{"v":1}"""))
    }

    @Test
    fun `a calendar that is only an early release default still parses`() {
        val parsed = calendar("""{"early_release_end":"13:00","exceptions":[]}""")
        assertEquals(java.time.LocalTime.of(13, 0), parsed!!.earlyReleaseEnd)
        assertTrue(parsed.exceptions.isEmpty())
    }
}
