package com.jeffers.phonediary.screens

import com.jeffers.phonediary.data.ExportRow
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId

class DiaryHistoryGroupingTest {
    @Test
    fun `groups synced and archived rows into descending local calendar days`() {
        val zone = ZoneId.of("America/Los_Angeles")
        val rows =
            listOf(
                ExportRow(eventId = "1", eventType = "SCREEN_ON", observedAt = "2026-12-28T09:00:00Z"),
                ExportRow(eventId = "2", eventType = "APP_FOREGROUND_STARTED", observedAt = "2026-12-29T18:00:00Z"),
                ExportRow(eventId = "3", eventType = "NOTIFICATION_POSTED", observedAt = "2026-12-29T22:15:00Z"),
            )

        val groups = groupDiaryHistoryByDay(rows, zone)
        assertEquals(2, groups.size)
        assertEquals("2026-12-29", groups[0].date.toString())
        assertEquals(listOf("3", "2"), groups[0].rows.map { it.eventId })
        assertEquals("2026-12-28", groups[1].date.toString())
        assertEquals(listOf("1"), groups[1].rows.map { it.eventId })
    }

    @Test
    fun `uses default and localized unknown date heading when observedAt is unparseable`() {
        val zone = ZoneId.of("UTC")
        val rows = listOf(ExportRow(eventId = "bad", eventType = "SCREEN_ON", observedAt = "not-a-timestamp"))

        val defaultGroups = groupDiaryHistoryByDay(rows, zone)
        assertEquals(1, defaultGroups.size)
        assertEquals(null, defaultGroups[0].date)
        assertEquals("Unknown date", defaultGroups[0].heading)

        val localizedGroups = groupDiaryHistoryByDay(rows, zone, unknownDateHeading = "Fecha desconocida")
        assertEquals(1, localizedGroups.size)
        assertEquals("Fecha desconocida", localizedGroups[0].heading)
    }

    @Test
    fun `formats known and unknown event types into human-readable words`() {
        assertEquals("opened", formatDiaryEventType("APP_FOREGROUND_STARTED"))
        assertEquals("closed", formatDiaryEventType("APP_FOREGROUND_ENDED"))
        assertEquals("installed", formatDiaryEventType("APP_INSTALLED"))
        assertEquals("removed", formatDiaryEventType("APP_UNINSTALLED"))
        assertEquals("notification", formatDiaryEventType("NOTIFICATION_POSTED"))
        assertEquals("phone screen change", formatDiaryEventType("SCREEN_ON"))
        assertEquals("place the phone was", formatDiaryEventType("LOCATION_SAMPLE"))
        assertEquals("custom sensor ping", formatDiaryEventType("CUSTOM_SENSOR_PING"))
        assertEquals("", formatDiaryEventType("   "))
    }

    @Test
    fun `builds merged row speech with and without preview text`() {
        val withPreview =
            ExportRow(
                eventId = "10",
                eventType = "NOTIFICATION_POSTED",
                observedAt = "2026-12-29T22:15:00Z",
                label = "Messages",
                text = "  Dinner at 6  ",
            )
        assertEquals(
            "2:15 PM. Messages. notification. Dinner at 6.",
            diaryHistoryRowSpeech(withPreview, "2:15 PM"),
        )

        val blankPreview =
            ExportRow(
                eventId = "11",
                eventType = "APP_FOREGROUND_STARTED",
                observedAt = "2026-12-29T22:16:00Z",
                label = "Browser",
                text = "   ",
            )
        assertEquals(
            "2:16 PM. Browser. opened.",
            diaryHistoryRowSpeech(blankPreview, "2:16 PM"),
        )

        val withoutSubject =
            ExportRow(
                eventId = "12",
                eventType = "SCREEN_ON",
                observedAt = "2026-12-29T22:17:00Z",
            )
        assertEquals(
            "2:17 PM. phone screen change.",
            diaryHistoryRowSpeech(withoutSubject, "2:17 PM"),
        )
    }
}
