package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.ZoneId

/**
 * The child's receipt. Two properties matter and are easy to break later: it must never
 * hold content, and it must not grow without bound on the child's own storage.
 */
@RunWith(RobolectricTestRunner::class)
class CaptureLogTest {
    @get:Rule
    val storage = StorageRule()

    @Test
    fun `records come back newest first`() {
        val log = CaptureLog(storage.database)
        val now = 1_700_000_000_000L
        log.record("NOTIFICATION_POSTED", "messages", now - 5_000)
        log.record("APP_FOREGROUND_STARTED", "browser", now)

        val all = log.all()
        assertEquals(listOf("browser", "messages"), all.map { it.label })
    }

    @Test
    fun `the log is capped, and drops the oldest`() {
        val log = CaptureLog(storage.database)
        repeat(CaptureLog.MAX_ENTRIES + 40) { i -> log.record("APP_FOREGROUND_STARTED", "app$i", 1_700_000_000_000L + i) }

        val all = log.all()
        assertEquals(CaptureLog.MAX_ENTRIES, all.size)
        assertTrue(all.first().label.endsWith("+39") || all.first().label == "app${CaptureLog.MAX_ENTRIES + 39}")
    }

    @Test
    fun `entries older than the window are dropped when writing`() {
        val now = 2_000_000_000_000L
        CaptureLog(storage.database).record("NOTIFICATION_POSTED", "old", now - CaptureLog.MAX_AGE_MILLIS - 1)
        CaptureLog(storage.database).record("NOTIFICATION_POSTED", "fresh", now)

        val labels = CaptureLog(storage.database).all().map { it.label }
        assertTrue("fresh" in labels)
        assertFalse("a fortnight-old record should have gone", "old" in labels)
    }

    @Test
    fun `today counts by plain word, not by enum`() {
        val log = CaptureLog(storage.database)
        val now = 1_700_000_000_000L
        // This case is about the counting, not the zone: the boundary it builds below is
        // a UTC midnight, so the zone is named rather than borrowed from the machine.
        val zone = ZoneId.of("UTC")
        val startOfToday = now - (now % 86_400_000L)
        log.record("NOTIFICATION_POSTED", "messages", startOfToday + 1_000)
        log.record("NOTIFICATION_POSTED", "messages", startOfToday + 2_000)
        log.record("LOCATION_SAMPLE", "", startOfToday + 3_000)
        log.record("NOTIFICATION_POSTED", "yesterday", startOfToday - 1)

        val today = log.today(now, zone)
        assertEquals(2, today["notifications"])
        assertEquals(1, today["where the phone was"])
        assertFalse("yesterday must not be counted", today.containsKey("other activity"))
    }

    @Test
    fun `a notification label is the app, never the message text`() {
        val event =
            DeviceEvent(
                eventId = "e1",
                eventType = "NOTIFICATION_POSTED",
                observedAt = "2026-11-23T10:00:00Z",
                payload =
                    JsonObject(
                        mapOf(
                            "package" to JsonPrimitive("com.example.chat"),
                            "title" to JsonPrimitive("Mum: where are you?"),
                            "text" to JsonPrimitive("come home now"),
                        ),
                    ),
            )

        val label = CaptureLog.labelFor(event)
        assertEquals("chat", label)
        assertFalse(label.contains("come home"))
        assertFalse(label.contains("Mum"))
    }

    @Test
    fun `a screen capture receipt names the event, never the captured words`() {
        val event =
            DeviceEvent(
                eventId = "e3",
                eventType = "SCREEN_TEXT",
                observedAt = "2026-11-23T10:00:00Z",
                payload =
                    JsonObject(
                        mapOf(
                            "package" to JsonPrimitive("com.example.bank"),
                            "screen_text" to JsonPrimitive("balance 1234.56 transfer"),
                            "snapshot" to JsonObject(mapOf("v" to JsonPrimitive("pd.screen_snapshot.v1"))),
                        ),
                    ),
            )

        val label = CaptureLog.labelFor(event)

        assertFalse(label.contains("balance"))
        assertFalse(label.contains("1234"))
        assertFalse(label.contains("snapshot"))
        assertFalse(label.contains("pd.screen_snapshot"))
    }

    @Test
    fun `a location record has no label to leak`() {
        val event =
            DeviceEvent(
                eventId = "e2",
                eventType = "LOCATION_SAMPLE",
                observedAt = "2026-11-23T10:00:00Z",
                payload = JsonObject(mapOf("lat" to JsonPrimitive(39.5), "lon" to JsonPrimitive(-119.8))),
            )
        assertEquals("Approximate location", CaptureLog.labelFor(event))
    }

    @Test
    fun `a count of one reads as a sentence, not as a broken plural`() {
        // The summary used to drop a trailing "s", which produced "1 apps opened" and
        // "1 times a limit was reached" on the receipt a child reads about herself.
        assertEquals("time a limit was reached", CaptureLog.phrase("times a limit was reached", 1))
        assertEquals("app opened", CaptureLog.phrase("apps opened", 1))
        assertEquals("phone restart", CaptureLog.phrase("phone restarts", 1))
        assertEquals("notification", CaptureLog.phrase("notifications", 1))
    }

    @Test
    fun `a count above one keeps the plural`() {
        assertEquals("times a limit was reached", CaptureLog.phrase("times a limit was reached", 2))
        assertEquals("apps opened", CaptureLog.phrase("apps opened", 0))
    }

    @Test
    fun `an unknown phrase is left alone rather than mangled`() {
        assertEquals("other activity", CaptureLog.phrase("other activity", 1))
    }

    @Test
    fun `a row says what happened, not only which app`() {
        // "23:57 Browser" cannot be told apart from "23:57 Browser" ten seconds earlier.
        assertEquals("Opened", CaptureLog.verb("APP_FOREGROUND_STARTED"))
        assertEquals("Closed", CaptureLog.verb("APP_FOREGROUND_ENDED"))
        assertEquals("Limit reached in", CaptureLog.verb("LIMIT_REACHED"))
    }

    @Test
    fun `labels that already say what happened get no verb`() {
        assertEquals("", CaptureLog.verb("LOCATION_SAMPLE"))
        assertEquals("", CaptureLog.verb("BOOT"))
    }

    @Test
    fun `switching the limits back on is phrased for the child, not for a log`() {
        assertEquals(
            "times the limits were switched back on",
            CaptureLog.word("GUARD_REARMED"),
        )
        assertEquals(
            "time the limits were switched back on",
            CaptureLog.phrase("times the limits were switched back on", 1),
        )
    }
}
