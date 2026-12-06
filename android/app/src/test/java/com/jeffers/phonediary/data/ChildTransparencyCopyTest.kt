package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The receipt a child reads about herself, and the sentence the block screen gives when a
 * request for more time cannot be sent.
 *
 * Neither may read as an error a child has to interpret. A day means her day, not the
 * server's; a full receipt keeps what happened most recently; and a failed request never
 * reads as though asking had granted the time.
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

    // ---------------------------------------------------------------- time requests

    private fun timeText(error: Throwable?): String = ErrorText.forTimeRequest(error)

    private val networkFailures =
        listOf(
            UnknownHostException("api.example.test"),
            SocketTimeoutException("connect timed out"),
            ConnectException("Connection refused"),
            IOException("read failed: ECONNRESET"),
            IllegalStateException("boom"),
        )

    /** Every reason a time request can fail, as `ApiError` reports it. */
    @Test
    fun `every server refusal of a time request has its own sentence`() {
        val sentences = ApiError.entries.map { timeText(ApiException(it, it.name)) }
        assertEquals("each refusal needs text of its own", ApiError.entries.size, sentences.toSet().size)
        assertTrue("a sentence must explain, not label", sentences.all { it.length > 25 })
    }

    /**
     * The screen is a child's, so a failure says what happened in words — never the
     * server's `PT4xx`, never a host name, never the platform's own `connect timed out`.
     */
    @Test
    fun `no time-request sentence leaks the machine's vocabulary`() {
        val failures: List<Throwable?> =
            ApiError.entries.map { ApiException(it, it.name, rawCode = "PT400") } +
                networkFailures + listOf(null)

        for (error in failures) {
            val text = timeText(error)
            val named = error?.let { it::class.simpleName } ?: "null"
            assertFalse("$named leaked a PT code: $text", text.contains("PT4"))
            assertFalse("$named leaked a host name: $text", text.contains("api.example.test"))
            assertFalse("$named leaked an exception name: $text", text.contains("Exception"))
            assertFalse("$named leaked an IO detail: $text", text.contains("ECONNRESET"))
            assertFalse("$named leaked an HTTP word: $text", text.contains("HTTP", ignoreCase = true))
        }
    }

    /**
     * The one rule that must hold in every branch: asking for more time never grants it.
     *
     * The app is still closed while the request is in flight, and a sentence that only
     * said "that didn't work" left a child free to read it as "and it let me in anyway" —
     * so the next tap on the blocked app looks like a crash rather than the answer she
     * was just given.
     */
    @Test
    fun `a failed time request never reads as if the limit had lifted`() {
        val failures: List<Throwable?> =
            ApiError.entries.map { ApiException(it, it.name) } + networkFailures + listOf(null)

        for (error in failures) {
            val text = timeText(error)
            val named = error?.let { it::class.simpleName } ?: "null"
            assertTrue("$named did not say the limit stands: $text", text.contains("Your limit still applies"))
        }
    }

    @Test
    fun `offline, slow, refused and unexpected failures are told apart`() {
        val sentences = networkFailures.map { timeText(it) }
        assertEquals("five causes need five sentences", networkFailures.size, sentences.toSet().size)
        assertTrue(
            "a name lookup that never answered is an offline phone",
            timeText(UnknownHostException("api.example.test")).contains("reach the internet"),
        )
        assertTrue(
            "a timeout is about how long it took",
            timeText(SocketTimeoutException("connect timed out")).contains("too long"),
        )
        assertTrue(
            "a refused connection is about reaching the family",
            timeText(ConnectException("Connection refused")).contains("connect to your family"),
        )
        assertTrue(
            "an unexpected failure says only that it failed",
            timeText(IllegalStateException("boom")).contains("Something went wrong"),
        )
    }

    /** A refusal the phone already wrote for the child is the whole answer. */
    @Test
    fun `a sentence the phone wrote for the child is passed through`() {
        val own = object : IOException("Ask a parent for a new code."), PersonFacing {}
        assertEquals("Ask a parent for a new code.", timeText(own))
    }
}
