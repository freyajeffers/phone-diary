package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerRemoteActions
import com.jeffers.phonediary.sync.RestrictedCommands
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant

/**
 * The integration path of a stop (R9-SM-01).
 *
 * A SET-verified stop is the whole chain: a Rekor entry that verifies against the pinned log,
 * bound to `REMOTE_STOP_ISSUED|<device>|<command>`, handed to the remote-action handler, which
 * records the stop in the collection record; the gate then blocks collection for the 72-hour
 * window and permits it once the window has lapsed.
 *
 * A valid Rekor bundle cannot be fabricated here (its SET is signed by Sigstore's private key),
 * so the accepted path is the server's current signature-only contract. The verified half is
 * exercised where it is real: `RekorVerifierTest` builds a signed tree with a fixture key and
 * proves the verifier's arithmetic, including that a proof for another command does not verify.
 * This class proves the part between them: what the handler records, what the gate reads back,
 * how a resume reopens it, and that every line survives as history.
 */
@RunWith(RobolectricTestRunner::class)
class EmergencyStopIntegrationTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val hour = 60L * 60L * 1000L
    private val now = 1_796_745_600_000L

    @Before
    fun reset() {
        listOf("pd_remote_actions", "collection_gate").forEach { name ->
            context
                .getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
        EmergencyStopCollection.fileFor(context).delete()
    }

    @After
    fun restoreProcessState() {
        // `CollectionGate` is process-wide; a test that installed an interlock must not leak it.
        CollectionGate.install(resolver = { false })
    }

    private fun store(): EmergencyStopStore = EmergencyStopStore.forContext(context)

    private fun stop(commandId: String = "cmd-stop") {
        val result =
            DeviceOwnerRemoteActions.applyEmergencyStop(
                context = context,
                commandId = commandId,
                rekorProof = null,
                nowMs = now,
            )
        assertNull(result.refusal)
    }

    @Test
    fun `a stop action lands in the collection record with its window`() {
        stop()

        val recorded = store().verdict().holdingAt(now)
        assertNotNull(recorded)
        assertEquals("cmd-stop", recorded?.commandId)
        assertEquals(now, recorded?.activatedAtMs)
        assertEquals(now + 72 * hour, recorded?.expiresAtMs)
    }

    @Test
    fun `the gate blocks collection for the 72 hour window and permits it after`() {
        stop()
        try {
            CollectionGate.install(resolver = { true }, interlock = { CollectionGateStore(context).isOpen(now + hour) })

            assertFalse("a stop blocks even a consented category", CollectionGate.allows("screen_text"))
            assertFalse(CollectionGate.allows("usage"))
        } finally {
            CollectionGate.install(resolver = { false })
        }
        val gate = CollectionGateStore(context)
        assertFalse(gate.isOpen(now + hour))
        assertFalse(gate.isOpen(now + 71 * hour))
        // Exactly at the expiry the window is over: the stop no longer holds the gate.
        assertTrue(gate.isOpen(now + 72 * hour))
        assertTrue(gate.isOpen(now + 73 * hour))
    }

    @Test
    fun `the stop record is append-only and every line carries a timestamp`() {
        stop()
        val firstLines = EmergencyStopCollection.fileFor(context).readLines().filter { it.isNotBlank() }
        assertEquals(1, firstLines.size)

        store().resume("cmd-resume", nowMs = now + hour, issuedAtMs = now + hour)

        val lines = EmergencyStopCollection.fileFor(context).readLines().filter { it.isNotBlank() }
        assertEquals("the first line must be unchanged", firstLines, lines.take(firstLines.size))
        assertEquals(2, lines.size)
        val all = store().read().signals
        assertTrue(all.all { it.recordedAtMs > 0L && it.activatedAtMs > 0L })
        assertEquals(listOf("cmd-stop", "cmd-resume"), all.map { it.commandId })
    }

    @Test
    fun `a resume from the command applier reopens the gate`() {
        stop()

        val verdict =
            RestrictedCommands.resumeCollection(
                context = context,
                commandId = "cmd-resume",
                issuedAtIso = Instant.ofEpochMilli(now + hour).toString(),
                signatureVerified = true,
                nowMs = now + hour,
            )

        assertNull(verdict)
        val gate = CollectionGateStore(context)
        assertTrue(gate.isOpen(now + hour))
        // The resume is a line in the record, not the removal of the stop's.
        assertEquals(
            listOf(EmergencyStopCollection.STOPPED, EmergencyStopCollection.RESUMED),
            gate.verdict(now + hour).signals.map { it.signal },
        )
    }

    @Test
    fun `an unsigned resume leaves the gate closed`() {
        stop()

        val verdict =
            RestrictedCommands.resumeCollection(
                context = context,
                commandId = "cmd-resume",
                issuedAtIso = Instant.ofEpochMilli(now + hour).toString(),
                signatureVerified = false,
                nowMs = now + hour,
            )

        assertEquals(RestrictedCommands.REASON_UNSIGNED, verdict)
        assertEquals("cmd-stop", CollectionGateStore(context).state(now + hour).commandId)
    }

    @Test
    fun `a resume issued before the stop does not reopen it`() {
        stop()

        val verdict =
            RestrictedCommands.resumeCollection(
                context = context,
                commandId = "cmd-resume",
                issuedAtIso = Instant.ofEpochMilli(now - hour).toString(),
                signatureVerified = true,
                nowMs = now + hour,
            )

        assertEquals("resume_precedes_stop", verdict)
        assertEquals("cmd-stop", CollectionGateStore(context).state(now + hour).commandId)
    }

    @Test
    fun `a stop delivered twice is one stop, and the first keeps the clock`() {
        stop()
        stop()

        // The remote-action ledger refuses a replayed command id before the record write, so
        // the record holds the stop once and the window never moves.
        val stops = store().read().signals.filter { it.isStop }
        assertEquals(1, stops.size)
        assertEquals(1, store().verdict().live.size)
        assertEquals(now, store().verdict().holdingAt(now)?.activatedAtMs)
    }
}
