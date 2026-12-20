package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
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
import org.robolectric.Shadows
import java.io.File
import java.util.Base64

/**
 * The wipe's life cycle on the device (R9-CR-03, R10-ADV8-04).
 *
 * The pure rules live in [RemoteActionGuard] and are tested there without Android. This class
 * covers the part that has to be true of the real ledger and the real journal: that the actor
 * reads the clock it is given, that a matured wipe is the only thing that reaches `wipeData`,
 * that a stop still inside its window blocks a wipe that is already due, and that every one of
 * those decisions leaves a journal line naming the command and its outcome.
 *
 * The device-owner check is faked through Robolectric's `DevicePolicyManager` shadow; nothing in
 * production changes for it. A valid Rekor bundle cannot be fabricated here (it needs Sigstore's
 * private key), so the accepted path is seeded the way the server would have left it, and the
 * rejected path is a proof with the right log id and a body that is not a hashedrekord.
 */
@RunWith(RobolectricTestRunner::class)
class RemoteWipeExecutionTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val now = 1_796_745_600_000L
    private val minute = 60_000L
    private val hour = 60 * minute

    @Before
    fun reset() {
        context
            .getSharedPreferences("pd_remote_actions", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        File(context.noBackupFilesDir, "remote_action_journal.jsonl").delete()
        val manager = context.getSystemService(DevicePolicyManager::class.java)
        Shadows.shadowOf(manager).setDeviceOwner(ComponentName(context.packageName, context.packageName))
    }

    private fun journal(): RemoteActionJournal = RemoteActionJournalStore.forContext(context)

    private fun seedScheduledWipe(
        commandId: String,
        atMs: Long,
    ): Long {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), commandId, atMs)
        RemoteActionStore.writeWipeState(context, scheduled)
        return scheduled.executeAtMs
    }

    private fun executedEntries(commandId: String) = journal().all().filter { it.actionId == commandId && it.outcome == "executed" }

    @Test
    fun `a wipe that matured executes and records the execution`() {
        val executeAt = seedScheduledWipe("cmd-wipe", now - 25 * hour)

        val result =
            DeviceOwnerRemoteActions.executeDueWipeIfNotCancelled(
                context = context,
                clearFrpBeforeWipe = false,
                nowMs = now,
            )

        assertTrue(result.error ?: "wipe executed", result.executed)
        val entries = executedEntries("cmd-wipe")
        assertEquals(1, entries.size)
        assertEquals("verified", entries.single().verification)
        assertEquals("remote_wipe", entries.single().kind)
        assertEquals(now, entries.single().outcomeAtMs)
        assertEquals(executeAt, entries.single().expiresAtMs)
        // The ledger must say it ran, so the countdown cannot fire twice.
        val state = RemoteActionStore.wipeState(context)
        assertNull(state.pendingCommandId)
        assertEquals("cmd-wipe", state.executedCommandId)
        assertEquals(now, state.executedAtMs)
    }

    @Test
    fun `a wipe inside its window does not execute`() {
        seedScheduledWipe("cmd-wipe", now)

        val result =
            DeviceOwnerRemoteActions.executeDueWipeIfNotCancelled(
                context = context,
                clearFrpBeforeWipe = false,
                nowMs = now + 23 * hour,
            )

        assertFalse(result.executed)
        assertEquals(RemoteActionGuard.REASON_COUNTDOWN_ACTIVE, result.error)
        assertEquals("cmd-wipe", RemoteActionStore.wipeState(context).pendingCommandId)
        assertTrue(executedEntries("cmd-wipe").isEmpty())
    }

    @Test
    fun `a stop still inside its window blocks a wipe that is already due`() {
        RemoteActionStore.writeStopState(
            context,
            RemoteActionGuard.stopApplied(RemoteStopState(), "cmd-stop", now - hour),
        )
        seedScheduledWipe("cmd-wipe", now - 25 * hour)

        val result =
            DeviceOwnerRemoteActions.executeDueWipeIfNotCancelled(
                context = context,
                clearFrpBeforeWipe = false,
                nowMs = now,
            )

        assertFalse(result.executed)
        assertEquals(RemoteActionGuard.REASON_WIPE_BLOCKED_72H, result.error)
        assertEquals("cmd-wipe", RemoteActionStore.wipeState(context).pendingCommandId)
        assertTrue(executedEntries("cmd-wipe").isEmpty())
        // The blocked wipe is journaled against the wipe that could not run, not against the
        // stop that forbade it.
        val dropped = journal().all().single { it.actionId == "cmd-wipe" && it.outcome == "dropped" }
        assertEquals("rejected:${RemoteActionGuard.REASON_WIPE_BLOCKED_72H}", dropped.verification)
        assertEquals(RemoteActionGuard.REASON_WIPE_BLOCKED_72H, dropped.detail)
    }

    @Test
    fun `a stop window no longer blocks a due wipe once it lapses`() {
        RemoteActionStore.writeStopState(
            context,
            RemoteActionGuard.stopApplied(RemoteStopState(), "cmd-stop", now - 73 * hour),
        )
        seedScheduledWipe("cmd-wipe", now - 25 * hour)

        val result =
            DeviceOwnerRemoteActions.executeDueWipeIfNotCancelled(
                context = context,
                clearFrpBeforeWipe = false,
                nowMs = now,
            )

        assertTrue(result.error ?: "wipe executed", result.executed)
        assertEquals(1, executedEntries("cmd-wipe").size)
    }

    @Test
    fun `a cancelled wipe does not execute after its window`() {
        val cancelled =
            RemoteActionGuard.wipeCancelledLocally(
                RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now),
                "cmd-wipe",
                now + hour,
            )
        RemoteActionStore.writeWipeState(context, cancelled)

        val result =
            DeviceOwnerRemoteActions.executeDueWipeIfNotCancelled(
                context = context,
                clearFrpBeforeWipe = false,
                nowMs = now + 48 * hour,
            )

        assertFalse(result.executed)
        assertEquals(RemoteActionGuard.REASON_NO_PENDING_WIPE, result.error)
        assertTrue(executedEntries("cmd-wipe").isEmpty())
    }

    @Test
    fun `a stop cancels a pending countdown and journals both decisions`() {
        RemoteActionStore.writeWipeState(
            context,
            RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now),
        )

        val result = DeviceOwnerRemoteActions.applyEmergencyStop(context, "cmd-stop", null, now + hour)

        assertNull(result.refusal)
        assertNull(RemoteActionStore.wipeState(context).pendingCommandId)
        val stop = journal().all().single { it.actionId == "cmd-stop" }
        assertEquals("remote_stop", stop.kind)
        assertEquals("activated", stop.outcome)
        assertEquals(now + hour, stop.activatedAtMs)
        assertEquals(now + hour + 72 * hour, stop.expiresAtMs)
        val cancellation = journal().all().single { it.actionId == "cmd-wipe" }
        assertEquals("cancelled", cancellation.outcome)
        assertTrue(cancellation.detail.orEmpty().contains("cmd-stop"))
    }

    @Test
    fun `a replayed stop is journaled as a replay and does not extend the window`() {
        DeviceOwnerRemoteActions.applyEmergencyStop(context, "cmd-stop", null, now)

        val replay = DeviceOwnerRemoteActions.applyEmergencyStop(context, "cmd-stop", null, now + 100 * hour)

        assertNull(replay.refusal)
        val entries = journal().all().filter { it.actionId == "cmd-stop" }
        assertEquals(2, entries.size)
        assertEquals("activated", entries.first().outcome)
        assertEquals("replayed", entries.last().outcome)
        val stop = RemoteActionStore.stopState(context)
        assertEquals(now, stop.activatedAtMs)
        assertEquals(now + 72 * hour, stop.expiresAtMs)
        assertFalse("a late replay must not reopen the block", RemoteActionGuard.stopHoldsWipe(stop, now + 100 * hour))
    }

    @Test
    fun `a wipe that is already pending is journaled as superseded and does not move the deadline`() {
        val first = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-1", now)
        val second = RemoteActionGuard.wipeScheduled(first, "cmd-2", now + 12 * hour)

        assertEquals(
            RemoteActionGuard.WIPE_COUNTDOWN_MS + now,
            second.executeAtMs,
        )
        assertEquals("cmd-1", second.pendingCommandId)
        assertEquals("superseded", DeviceOwnerRemoteActions.wipeScheduleJournalOutcome(first, "cmd-2", second))
        // A replay of the command that started the countdown is not a second scheduling.
        assertEquals("replayed", DeviceOwnerRemoteActions.wipeScheduleJournalOutcome(first, "cmd-1", second))
        // A command after a cancellation starts a fresh window and is the one that scheduled it.
        val cancelled = RemoteActionGuard.wipeCancelledLocally(first, "cmd-1", now)
        val next = RemoteActionGuard.wipeScheduled(cancelled, "cmd-2", now + hour)
        assertEquals("scheduled", DeviceOwnerRemoteActions.wipeScheduleJournalOutcome(cancelled, "cmd-2", next))
    }

    @Test
    fun `a stop and a wipe are bound to different log subjects`() {
        val stop = RekorVerifier.stopSubjectDigest("device-1", "cmd-1")
        val wipe = RekorVerifier.wipeSubjectDigest("device-1", "cmd-1")

        assertFalse("a wipe proof must not be usable as a stop", stop == wipe)
        assertEquals(stop, RekorVerifier.stopSubjectDigest("device-1", "cmd-1"))
        assertEquals(wipe, RekorVerifier.wipeSubjectDigest("device-1", "cmd-1"))
    }

    @Test
    fun `a wipe that did not run stays pending and is not marked executed`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now - 25 * hour)

        val failed = DeviceOwnerRemoteActions.wipeExecutionResultState(scheduled, "cmd-wipe", now, succeeded = false)
        assertEquals("cmd-wipe", failed.pendingCommandId)
        assertEquals(scheduled.executeAtMs, failed.executeAtMs)
        assertNull(failed.executedCommandId)
        assertEquals(0L, failed.executedAtMs)

        val ran = DeviceOwnerRemoteActions.wipeExecutionResultState(scheduled, "cmd-wipe", now, succeeded = true)
        assertNull(ran.pendingCommandId)
        assertEquals(0L, ran.executeAtMs)
        assertEquals("cmd-wipe", ran.executedCommandId)
        assertEquals(now, ran.executedAtMs)
    }

    @Test
    fun `a wipe with an unverifiable log entry is dropped and journaled`() {
        val proof = tamperedProof()

        val result =
            DeviceOwnerRemoteActions.scheduleRemoteWipe(
                context = context,
                deviceId = "device-1",
                commandId = "cmd-wipe",
                expiresAtSeconds = now / 1000L + 3_600L,
                dualSignatureVerified = true,
                rekorProof = proof,
                nowMs = now,
            )

        assertFalse(result.executed)
        assertNotNull(result.error)
        val entry = journal().all().single { it.actionId == "cmd-wipe" }
        assertTrue(entry.verification, entry.verification.startsWith("rejected:"))
        assertEquals("dropped", entry.outcome)
        assertEquals(result.error, entry.detail)
        assertNull(RemoteActionStore.wipeState(context).pendingCommandId)
    }

    @Test
    fun `a wipe without a verified signature is refused`() {
        val result =
            DeviceOwnerRemoteActions.scheduleRemoteWipe(
                context = context,
                deviceId = "device-1",
                commandId = "cmd-wipe",
                expiresAtSeconds = now / 1000L + 3_600L,
                dualSignatureVerified = false,
                rekorProof = null,
                nowMs = now,
            )

        assertFalse(result.executed)
        assertEquals(RemoteActionGuard.REASON_SIGNATURE_REQUIRED, result.error)
        val entry = journal().all().single { it.actionId == "cmd-wipe" }
        assertEquals("dropped", entry.outcome)
        assertEquals(RemoteActionGuard.REASON_SIGNATURE_REQUIRED, entry.detail)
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
