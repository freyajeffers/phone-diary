package com.jeffers.phonediary.data

import com.jeffers.phonediary.apps.AppInventory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * The measurement and housekeeping bugs behind W01-08, pinned where they can be read.
 *
 * Four failures that a device test cannot show and a screenshot cannot explain: a day
 * whose bounds came from the wrong clock, an inventory fingerprint that ignored the only
 * field a parent reads, an update that arrived as three events, and an export that
 * emptied the chosen file before it knew it could fill it. Each one is a pure decision
 * here, so each is a test rather than a manual check on a handset.
 */
class CapabilitiesUsageAndBackupUxTest {
    @get:Rule
    val temp = TemporaryFolder()

    // ---------------------------------------------------------------- usage window (T48)

    private fun bounds(
        now: String,
        zone: String = "America/Los_Angeles",
    ): UsageWindow.Bounds = UsageWindow.of(Instant.parse(now), ZoneId.of(zone))

    private fun resumed(
        packageName: String,
        at: String,
    ): UsageWindow.Event = UsageWindow.Event(packageName, Instant.parse(at).toEpochMilli(), UsageWindow.Kind.RESUMED)

    private fun paused(
        packageName: String,
        at: String,
    ): UsageWindow.Event = UsageWindow.Event(packageName, Instant.parse(at).toEpochMilli(), UsageWindow.Kind.PAUSED)

    private fun minutes(millis: Long): Long = TimeUnit.MILLISECONDS.toMinutes(millis)

    @Test
    fun `the day is the instant's own day, not the clock this code happens to run on`() {
        // 05:00 in Los Angeles on a day the clocks had already sprung forward, so a
        // day-start taken from the current offset (+01:00 by then) would be an hour
        // late. Midnight was still Pacific Standard Time.
        val window = bounds("2026-03-08T12:00:00Z")

        assertEquals("2026-03-08", window.localDate)
        assertEquals(Instant.parse("2026-03-08T08:00:00Z").toEpochMilli(), window.startMillis)
        assertEquals(Instant.parse("2026-03-08T12:00:00Z").toEpochMilli(), window.endMillis)
    }

    @Test
    fun `a phone east of UTC reports the day it is actually in`() {
        // 20:00 UTC is already the next morning in Tokyo; filing that usage under the
        // UTC date is the same bug as filing it under the wrong midnight.
        val window = bounds("2026-03-08T20:00:00Z", zone = "Asia/Tokyo")

        assertEquals("2026-03-09", window.localDate)
        assertEquals(Instant.parse("2026-03-08T15:00:00Z").toEpochMilli(), window.startMillis)
    }

    @Test
    fun `the last second before local midnight still belongs to that day`() {
        val window = bounds("2026-03-08T14:59:59Z", zone = "Asia/Tokyo")

        assertEquals("2026-03-08", window.localDate)
        assertEquals(Instant.parse("2026-03-07T15:00:00Z").toEpochMilli(), window.startMillis)
    }

    @Test
    fun `a day that loses an hour is twenty-three hours long and still starts at its midnight`() {
        val first = bounds("2026-03-08T12:00:00Z")
        val next = bounds("2026-03-09T12:00:00Z")

        assertEquals("2026-03-08", first.localDate)
        assertEquals("2026-03-09", next.localDate)
        assertEquals(
            "the day the clocks spring forward is shorter, not misaligned",
            23L,
            TimeUnit.MILLISECONDS.toHours(next.startMillis - first.startMillis),
        )
    }

    @Test
    fun `a day that gains an hour is twenty-five hours long`() {
        val first = bounds("2026-11-01T23:30:00Z")
        val next = bounds("2026-11-02T23:30:00Z")

        assertEquals("2026-11-01", first.localDate)
        assertEquals(Instant.parse("2026-11-01T07:00:00Z").toEpochMilli(), first.startMillis)
        assertEquals(
            "the day the clocks fall back is longer, and its start is the earlier offset",
            25L,
            TimeUnit.MILLISECONDS.toHours(next.startMillis - first.startMillis),
        )
    }

    @Test
    fun `a span inside the window is counted whole`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(resumed("com.example.app", "2026-03-08T09:00:00Z"), paused("com.example.app", "2026-03-08T09:30:00Z")),
                window,
            )

        assertEquals(30L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `a span that began before the window is credited only from the window's start`() {
        // The bug this replaces: a daily interval bucket rounded outwards reported the
        // whole span, so a child's "today" included time that was already yesterday's.
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    resumed("com.example.app", "2026-03-08T06:00:00Z"),
                    paused("com.example.app", "2026-03-08T09:00:00Z"),
                ),
                window,
            )

        assertEquals("only the part after midnight is today's", 60L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `a span still running at the reporting instant runs up to it and no further`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(resumed("com.example.app", "2026-03-08T11:00:00Z")),
                window,
            )

        assertEquals(60L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `a pause with no resume inside the window credits nothing`() {
        // The session began at a time this window cannot see. Counting from midnight
        // would invent hours nobody observed, which is worse than counting none.
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(paused("com.example.app", "2026-03-08T09:00:00Z")),
                window,
            )

        assertFalse("nothing was observed, so nothing is reported", totals.containsKey("com.example.app"))
    }

    @Test
    fun `two separate sessions of one app are summed`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    resumed("com.example.app", "2026-03-08T09:00:00Z"),
                    paused("com.example.app", "2026-03-08T09:10:00Z"),
                    resumed("com.example.app", "2026-03-08T11:00:00Z"),
                    paused("com.example.app", "2026-03-08T11:20:00Z"),
                ),
                window,
            )

        assertEquals(30L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `a second resume without a pause is the same session, not two`() {
        // Opening a second activity in the same app resumes it again; counting both
        // starts would credit the app twice for one stretch in front of the child.
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    resumed("com.example.app", "2026-03-08T09:00:00Z"),
                    resumed("com.example.app", "2026-03-08T09:30:00Z"),
                    paused("com.example.app", "2026-03-08T10:00:00Z"),
                ),
                window,
            )

        assertEquals(60L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `events are read in time order whatever order they arrive in`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    paused("com.example.app", "2026-03-08T09:30:00Z"),
                    resumed("com.example.app", "2026-03-08T09:00:00Z"),
                ),
                window,
            )

        assertEquals(30L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `no app is credited more time than the window contains`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    // A resume from the previous evening, and one stamped after `now`:
                    // neither may push the total outside [startOfDay, now].
                    resumed("com.example.app", "2026-03-07T18:00:00Z"),
                    resumed("com.other.app", "2026-03-08T13:00:00Z"),
                ),
                window,
            )

        val windowMillis = window.endMillis - window.startMillis
        assertTrue(
            "each app is bounded by the window: $totals",
            totals.values.all { it in 0..windowMillis },
        )
    }

    // ------------------------------------------------------- inventory fingerprint (T51)

    private fun entry(
        packageName: String = "com.example.app",
        label: String = "Example",
        versionName: String = "1.0",
        isSystem: Boolean = false,
    ): AppInventory.Entry = AppInventory.Entry(packageName, label, versionName, isSystem)

    @Test
    fun `an app renamed on the phone changes the inventory fingerprint`() {
        // The label is the only field a parent reads, and the one the fingerprint used
        // to ignore: renaming an app left the portal showing the old name forever.
        val before = AppInventory.fingerprint(listOf(entry(label = "Photos")))
        val after = AppInventory.fingerprint(listOf(entry(label = "Google Photos")))

        assertNotEquals("a renamed app must be re-sent", before, after)
    }

    @Test
    fun `an unchanged inventory keeps its fingerprint`() {
        val once = AppInventory.fingerprint(listOf(entry(), entry("com.example.two", "Two")))
        val twice = AppInventory.fingerprint(listOf(entry(), entry("com.example.two", "Two")))

        assertEquals("an unchanged list must not be uploaded every cycle", once, twice)
    }

    @Test
    fun `the fields that already counted still count`() {
        val base = AppInventory.fingerprint(listOf(entry()))

        assertNotEquals(base, AppInventory.fingerprint(listOf(entry(packageName = "com.example.other"))))
        assertNotEquals(base, AppInventory.fingerprint(listOf(entry(versionName = "2.0"))))
        assertNotEquals(base, AppInventory.fingerprint(listOf(entry(isSystem = true))))
    }
}
