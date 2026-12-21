package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The stop record and the gate over it (R9-SM-01).
 *
 * The invariants that matter are the ones a mutable boolean could not keep: the record is
 * append-only and every line is timestamped, a stop blocks collection for its whole window and
 * is permitted after it, a replayed or early resume reopens nothing, and a record that cannot be
 * read leaves the gate closed rather than open. The file is treated the way the phone treats it
 * — a fresh reader over the same file is a reboot.
 */
class EmergencyStopRecordTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val hour = 60L * 60L * 1000L
    private val now = 1_796_745_600_000L
    private lateinit var file: File

    @org.junit.Before
    fun setUp() {
        file = File(folder.root, EmergencyStopCollection.FILE_NAME)
    }

    private fun store(): EmergencyStopStore = EmergencyStopStore(file)

    @Test
    fun `an empty record is open, and a missing file is not an error`() {
        val verdict = store().verdict()

        assertEquals(StopVerdict(), verdict)
        assertFalse(verdict.stoppedAt(now))
        assertEquals(CollectionGate.Verdict.Open, CollectionGate.decide(verdict, now))
    }

    @Test
    fun `a stop is recorded with its timestamps and blocks until its window ends`() {
        val verdict = store().stop("cmd-stop", EmergencyStopCollection.SOURCE_PARENT, now)

        val stop = verdict.holdingAt(now)
        assertNotNull(stop)
        assertEquals("cmd-stop", stop?.commandId)
        assertEquals(now, stop?.recordedAtMs)
        assertEquals(now, stop?.activatedAtMs)
        assertEquals(now + EmergencyStopCollection.DEFAULT_WINDOW_MS, stop?.expiresAtMs)
        assertEquals(
            CollectionGate.Verdict.Blocked(CollectionGate.REASON_STOP_ACTIVE),
            CollectionGate.decide(verdict, now),
        )
    }

    @Test
    fun `collection is permitted after the stop's window expires`() {
        val verdict = store().stop("cmd-stop", EmergencyStopCollection.SOURCE_PARENT, now)
        val after = now + EmergencyStopCollection.DEFAULT_WINDOW_MS

        assertFalse(verdict.stoppedAt(after))
        assertFalse(verdict.windowHolds(after))
        assertEquals(CollectionGate.Verdict.Open, CollectionGate.decide(verdict, after))
    }

    @Test
    fun `a stop with no window holds after any amount of time`() {
        val verdict =
            EmergencyStopCollection.fold(
                listOf(
                    EmergencyStopCollection.stopSignal(
                        commandId = "local",
                        source = EmergencyStopCollection.SOURCE_LOCAL,
                        nowMs = now,
                        windowMs = EmergencyStopCollection.NO_WINDOW,
                    ),
                ),
            )

        assertTrue(verdict.blocksAt(now + 10_000 * hour))
        // A windowless stop holds forever and has no window: the wipe block's question is
        // answered by the window, and this stop never bought one.
        assertFalse(verdict.windowHolds(now + 10_000 * hour))
    }

    @Test
    fun `a later resume ends the stop, and the stop remains in the record`() {
        val store = store()
        store.stop("cmd-stop", EmergencyStopCollection.SOURCE_PARENT, now)
        val verdict = store.resume("cmd-resume", nowMs = now + hour, issuedAtMs = now + hour)

        assertFalse(verdict.stoppedAt(now + hour))
        assertEquals(CollectionGate.Verdict.Open, CollectionGate.decide(verdict, now + hour))
        // Append-only: both lines are still there, and the stop is still readable.
        assertEquals(2, verdict.signals.size)
        assertEquals(listOf(EmergencyStopCollection.STOPPED, EmergencyStopCollection.RESUMED), verdict.signals.map { it.signal })
        assertEquals("cmd-resume", verdict.lastResume?.commandId)
    }

    @Test
    fun `a resume issued before the stop cannot reopen it`() {
        val store = store()
        store.stop("cmd-stop", EmergencyStopCollection.SOURCE_PARENT, now)
        val verdict = store.resume("cmd-resume", nowMs = now + hour, issuedAtMs = now - hour)

        assertTrue(verdict.stoppedAt(now + hour))
        assertEquals(CollectionGate.Verdict.Blocked(CollectionGate.REASON_STOP_ACTIVE), CollectionGate.decide(verdict, now + hour))
    }

    @Test
    fun `a duplicated stop line is one stop`() {
        val store = store()
        store.stop("cmd-stop", EmergencyStopCollection.SOURCE_PARENT, now)
        val verdict = store.stop("cmd-stop", EmergencyStopCollection.SOURCE_PARENT, now + hour)

        assertEquals(1, verdict.live.size)
        assertEquals(now, verdict.holdingAt(now)?.activatedAtMs)
    }

    @Test
    fun `the record survives a new reader, and every line is timestamped`() {
        store().stop("cmd-stop", EmergencyStopCollection.SOURCE_PARENT, now)

        val lines = file.readLines().filter { it.isNotBlank() }
        assertEquals(1, lines.size)
        val rebooted = store().verdict()
        assertTrue(rebooted.stoppedAt(now))
        assertEquals(now, rebooted.holdingAt(now)?.recordedAtMs)
    }

    @Test
    fun `a torn trailing write is ignored and the lines before it survive`() {
        store().stop("cmd-stop", EmergencyStopCollection.SOURCE_PARENT, now)
        // The crash-in-the-middle case: half a JSON line, no newline.
        file.appendText("{\"signal\":\"RESUMED\",\"commandId\":\"cmd-res")

        val record = store().read()

        assertEquals(0, record.corruptLines)
        assertEquals(1, record.signals.size)
        assertTrue(store().verdict().stoppedAt(now))
    }

    @Test
    fun `a corrupt line in the middle fails the gate closed`() {
        store().stop("cmd-stop", EmergencyStopCollection.SOURCE_PARENT, now)
        // A well-formed line after the garbage: this is not a torn tail any more.
        file.appendText("not json\n")
        file.appendText(
            EmergencyStopCollection.resumeSignal("cmd-resume", now + hour).let { signal ->
                "{\"signal\":\"${signal.signal}\",\"commandId\":\"${signal.commandId}\",\"source\":\"${signal.source}\"," +
                    "\"recordedAtMs\":${signal.recordedAtMs},\"activatedAtMs\":${signal.activatedAtMs},\"expiresAtMs\":0}\n"
            },
        )

        val record = store().read()

        assertEquals(1, record.corruptLines)
        assertEquals(
            CollectionGate.Verdict.Blocked(CollectionGate.REASON_UNREADABLE),
            CollectionGate.decide(EmergencyStopCollection.fold(record.signals, corrupt = true), now + 2 * hour),
        )
    }

    @Test
    fun `an unreadable record blocks collection instead of opening it`() {
        // A directory where the file should be: exists, cannot be read as text.
        file.mkdirs()

        val verdict =
            CollectionGate.evaluate(
                read = { EmergencyStopStore(file).verdict() },
                nowMs = now,
            )

        assertEquals(CollectionGate.Verdict.Blocked(CollectionGate.REASON_UNREADABLE), verdict)
    }

    @Test
    fun `the gate refuses every category while the stop is live`() {
        try {
            CollectionGate.install(resolver = { true }, interlock = { false })

            assertFalse(CollectionGate.allows("screen_text"))
            assertFalse("a stop halts the categories that need no local consent too", CollectionGate.allows("usage"))
            assertFalse(CollectionGate.allows("location"))

            CollectionGate.install(resolver = { true }, interlock = { true })
            assertTrue(CollectionGate.allows("screen_text"))
            assertTrue(CollectionGate.allows("usage"))
        } finally {
            // The gate is process-wide state; leaving it installed would leak into later tests.
            CollectionGate.install(resolver = { false })
        }
    }

    @Test
    fun `an interlock that throws is closed, not open`() {
        try {
            CollectionGate.install(
                resolver = { true },
                interlock = { error("the stop record is unreachable") },
            )

            assertFalse(CollectionGate.allows("usage"))
        } finally {
            CollectionGate.install(resolver = { false })
        }
    }

    @Test
    fun `parsing refuses a line that is not a signal this build wrote`() {
        val json =
            kotlinx.serialization.json.Json {
                ignoreUnknownKeys = true
            }

        assertNull(EmergencyStopCollection.parse("", json))
        assertNull(EmergencyStopCollection.parse("{\"signal\":\"PAUSED\",\"commandId\":\"c\"}", json))
        assertNull(EmergencyStopCollection.parse("{\"signal\":\"STOPPED\",\"commandId\":\"\"}", json))
        assertNotNull(
            EmergencyStopCollection.parse(
                "{\"signal\":\"STOPPED\",\"commandId\":\"c\",\"source\":\"s\",\"recordedAtMs\":1,\"activatedAtMs\":1,\"expiresAtMs\":2}",
                json,
            ),
        )
    }
}
