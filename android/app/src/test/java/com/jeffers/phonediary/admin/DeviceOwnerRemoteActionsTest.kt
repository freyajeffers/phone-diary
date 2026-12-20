package com.jeffers.phonediary.admin

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.Base64

/**
 * The device-side stop path (R9-CR-03, R10-ADV8-04).
 *
 * What these pin down: a stop activates immediately, its 72h expiry is what the wipe block
 * reads, a replayed stop does not move the window, and a stop carrying a log entry that does
 * not verify is dropped rather than honored. The journal is read back from the real
 * `noBackupFilesDir` file, so the tests exercise the same artifact a reboot leaves behind.
 *
 * A valid Rekor bundle cannot be fabricated in a test (it needs Sigstore's private key), so the
 * accepted path is the server's signature-only contract and the rejected path is a bundle with a
 * valid log id and a body that is not a hashedrekord. The verifier itself is covered by
 * `RekorVerifierTest`/`RekorTransparency` with fixture keys.
 */
@RunWith(RobolectricTestRunner::class)
class DeviceOwnerRemoteActionsTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val now = 1_796_745_600_000L
    private val hour = 60L * 60L * 1000L

    private fun journal(): FileRemoteActionJournal = FileRemoteActionJournal(File(context.noBackupFilesDir, "remote_action_journal.jsonl"))

    @Test
    fun `a stop activates immediately and records its 72 hour expiry`() {
        val result = DeviceOwnerRemoteActions.applyEmergencyStop(context, "cmd-stop", null, now)

        assertNull(result.refusal)
        val entry = journal().all().single { it.actionId == "cmd-stop" }
        assertEquals("remote_stop", entry.kind)
        assertEquals("signature_only", entry.verification)
        assertEquals(now, entry.activatedAtMs)
        assertEquals(now + 72 * hour, entry.expiresAtMs)
        assertEquals("activated", entry.outcome)
        assertEquals(now, entry.outcomeAtMs)
    }

    @Test
    fun `a replayed stop does not move the window`() {
        DeviceOwnerRemoteActions.applyEmergencyStop(context, "cmd-stop", null, now)

        val replay = DeviceOwnerRemoteActions.applyEmergencyStop(context, "cmd-stop", null, now + 100 * hour)

        assertNull(replay.refusal)
        val entries = journal().all().filter { it.actionId == "cmd-stop" }
        assertEquals(2, entries.size)
        val activated = entries.first { it.outcome == "activated" }
        assertEquals(now, activated.activatedAtMs)
        assertEquals(now + 72 * hour, activated.expiresAtMs)
        val replayEntry = entries.first { it.outcome == "replayed" }
        assertEquals(now, replayEntry.activatedAtMs)
        assertEquals(now + 72 * hour, replayEntry.expiresAtMs)
        // The wipe ledger's legacy block field must not have been extended by the replay.
        assertEquals(now + 72 * hour, replay.state.blockedUntilMs)
    }

    @Test
    fun `a stop with an unverifiable log entry is dropped and journaled`() {
        val proof = tamperedProof()
        val result = DeviceOwnerRemoteActions.applyEmergencyStop(context, "cmd-bad", proof, now)

        assertNotNull(result.refusal)
        val entry = journal().all().single { it.actionId == "cmd-bad" }
        assertTrue(entry.verification.startsWith("rejected:"))
        assertEquals("dropped", entry.outcome)
        assertEquals(result.refusal, entry.detail)
    }

    @Test
    fun `a cancellation with nothing pending is a no-op`() {
        val cancelled = DeviceOwnerRemoteActions.cancelPendingWipeByLocalAuth(context, now, verified = true)

        assertEquals(false, cancelled)
        assertTrue(journal().all().isEmpty())
    }

    private fun tamperedProof(): RekorVerifier.Proof =
        RekorVerifier.Proof(
            logIdHex = RekorVerifier.LOG_ID_HEX,
            logIndex = 0L,
            treeSize = 1L,
            integratedTime = now / 1000L,
            bodyBase64 = Base64.getEncoder().encodeToString("{}".toByteArray(Charsets.UTF_8)),
            setPayload = ByteArray(0),
            setSignatureBase64 = "AAAA",
            inclusionHashesHex = emptyList(),
            rootHashHex = "00".repeat(32),
        )
}
