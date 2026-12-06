package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The receipt a child reads about herself: which day it counts, and which lines survive
 * the cap.
 *
 * Both were wrong in ways no screen showed as an error. The day began at a UTC boundary
 * that in California falls at 17:00 the previous afternoon, so a receipt opened late in
 * the evening dropped the morning; and the cap, once the log was full, kept the oldest
 * lines and threw away the line before the newest.
 */
class ChildTransparencyCopyTest {
    private val pacific = ZoneId.of("America/Los_Angeles")

    private fun tempFile(): File = File(Files.createTempDirectory("captures").toFile(), "captures.json")

    private fun at(
        zone: ZoneId,
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
    ): Long = ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    /**
     * The receipt is read late at night, and it has to mean *her* day.
     *
     * The boundary used to be `now - (now % 86_400_000L)`, which is midnight in UTC. In
     * California that lands at 17:00 the previous afternoon, so at 23:57 the screen
     * counted the seven hours since then and quietly dropped the morning: a child
     * checking what her family knows about today would see a receipt that disagreed with
     * her memory of the day. Both edges are pinned here — a noon record from the same
     * local day must be counted, and one from three minutes before local midnight
     * yesterday must not.
     */
    @Test
    fun `a receipt read at 23-57 counts the child's whole day, not the hours since UTC midnight`() {
        val log = CaptureLog(tempFile())
        val now = at(pacific, 2026, 6, 1, 23, 57)
        log.record("NOTIFICATION_POSTED", "this-morning", at(pacific, 2026, 6, 1, 12, 0))
        log.record("NOTIFICATION_POSTED", "just-now", at(pacific, 2026, 6, 1, 23, 50))
        log.record("NOTIFICATION_POSTED", "yesterday", at(pacific, 2026, 5, 31, 23, 59))

        // Two, not one (the UTC boundary would have lost the morning) and not three (a
        // boundary that reached back past local midnight would have taken yesterday too).
        assertEquals(mapOf("notifications" to 2), log.today(now, pacific))
    }

    /**
     * Chile moves the clock from 00:00 straight to 01:00 on this date, so there is no
     * local midnight to file anything under. The day still begins — at the first instant
     * that exists — and a fixed-offset calculation either throws or invents a wall time.
     */
    @Test
    fun `a day begins at the first instant a zone has, even when midnight is skipped`() {
        val santiago = ZoneId.of("America/Santiago")
        val log = CaptureLog(tempFile())
        val now = at(santiago, 2026, 9, 6, 12, 0)
        log.record("NOTIFICATION_POSTED", "first-thing", at(santiago, 2026, 9, 6, 1, 0))
        log.record("NOTIFICATION_POSTED", "last-night", at(santiago, 2026, 9, 5, 23, 59))

        assertEquals(mapOf("notifications" to 1), log.today(now, santiago))
    }

    /**
     * The receipt is capped, and the cap has to keep the recent end of it.
     *
     * `allLocked()` answers newest first, so the record being written was appended to the
     * end of the list and the old `while (size > MAX) removeAt(0)` deleted from the head:
     * once the log was full, every write kept the new line and threw away the line before
     * it, leaving the first 299 receipts ever written and a one-entry hole in front of
     * the present. The whole surviving window is pinned here, not just its size.
     */
    @Test
    fun `the cap drops the oldest receipts, not the one before the newest`() {
        val log = CaptureLog(tempFile())
        val base = 1_700_000_000_000L
        val total = CaptureLog.MAX_ENTRIES + 40
        repeat(total) { i -> log.record("APP_FOREGROUND_STARTED", "app$i", base + i) }

        val labels = log.all().map { it.label }
        assertEquals(CaptureLog.MAX_ENTRIES, labels.size)
        assertEquals("app${total - 1}", labels.first())
        assertEquals((total - CaptureLog.MAX_ENTRIES until total).map { "app$it" }.reversed(), labels)
    }
}
