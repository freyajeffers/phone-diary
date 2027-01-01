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
}
