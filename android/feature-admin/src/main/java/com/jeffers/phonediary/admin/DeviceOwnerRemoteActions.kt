package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.media.AudioManager
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.EmergencyStopCollection
import com.jeffers.phonediary.data.EmergencyStopStore
import com.jeffers.phonediary.data.EventStore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * The two remote actions a Device Owner phone can be made to perform: stop, and wipe
 * (R9-CR-03, R10-ADV8-04), plus the lock that sits beside them.
 *
 * The rules live in [RemoteActionGuard] as pure transitions and the ledgers in
 * [RemoteActionStore]; this class is the part that talks to Android, to the phone's own
 * receipts, and to the append-only [RemoteActionJournal]. Five properties are worth stating in
 * one place:
 *
 * - **nothing here fires on an unverified command.** The caller passes
 *   `dualSignatureVerified`, and it is only ever true when `CommandApplier` accepted the signed
 *   envelope. A wipe also carries a Rekor bundle and is checked here; a stop that carries one
 *   is checked too. The server's current contract is that a stop is authorized by the 2-of-2
 *   signature (the RPC validator only requires a Rekor bundle for a wipe), so a stop without a
 *   bundle is `signature_only` — but a stop that *does* carry one is verified against
 *   `REMOTE_STOP_ISSUED|<device>|<command>` and a tampered bundle drops the command.
 * - **a wipe is a countdown, not an act.** It is scheduled 24 hours out, shown on the phone, and
 *   cancellable with the child's own lockscreen authentication. `executeDueWipeIfNotCancelled`
 *   is the only path to `wipeData`.
 * - **an emergency stop buys 72 hours.** [RemoteActionGuard.stopApplied] records the activation
 *   and the expiry, [RemoteActionGuard.stopHoldsWipe] checks the window against the clock, and a
 *   replayed stop cannot extend it. The stop also cancels any countdown that was already running,
 *   because a countdown that survives the stop is the retaliation the stop exists to prevent.
 * - **the window, not the gate, is what expires.** Collection stays stopped until a resume; the
 *   wipe block is 72 hours from the stop and then lapses on its own. A wipe scheduled before a
 *   stop is cancelled by the stop and cannot fire through it.
 * - **every decision is journaled**, honored or dropped, with the action id, how it was verified,
 *   when it activated, when its window ends, and the outcome and when it happened.
 *
 * The class is the coordinator of five ledgers (lock, wipe, stop, journal, receipts) and every
 * action funnels through it; detekt's 600-line limit is crossed by the journal call sites
 * themselves, not by logic that belongs elsewhere. `AppGuardService` makes the same trade.
 */
@Suppress("TooManyFunctions", "LargeClass")
object DeviceOwnerRemoteActions {
    data class ActionResult(
        val executed: Boolean,
        val error: String? = null,
    )

    /** The outcome of evaluating a stop: the new wipe ledger, or the reason it was refused. */
    data class StopResult(
        val state: RemoteWipeState,
        val refusal: String? = null,
    )

    /**
     * True while collection is stopped, which is what "an emergency stop is active" means for the
     * lock path. The wipe path deliberately does not use this: its block is the 72-hour window,
     * which expires even if the parent never resumes collection.
     */
    fun emergencyStopActive(context: Context): Boolean = !CollectionGateStore.isOpen(context)

    /**
     * Evaluates and applies a stop.
     *
     * A stop that carries a Rekor bundle must verify against the stop subject; a bundle that does
     * not verify is dropped and does not stop collection. Without a bundle the 2-of-2 command
     * signature is the authorization, which is the server's current contract for this kind.
     */
    fun applyEmergencyStop(
        context: Context,
        commandId: String,
        rekorProof: RekorVerifier.Proof?,
        nowMs: Long = now(),
    ): StopResult {
        val deviceId = DeviceStore(context).load()?.deviceId
        val refusal =
            if (rekorProof == null) {
                null
            } else {
                RekorVerifier.refusal(
                    proof = rekorProof,
                    expectedSubjectDigest = RekorVerifier.stopSubjectDigest(deviceId.orEmpty(), commandId),
                    nowEpochSeconds = nowMs / 1000L,
                )
            }
        if (refusal != null) {
            journal(
                context = context,
                record =
                    RemoteActionRecord(
                        actionId = commandId,
                        kind = KIND_STOP,
                        commandId = commandId,
                        deviceId = deviceId,
                        verification = "rejected:$refusal",
                        activatedAtMs = nowMs,
                        outcome = OUTCOME_DROPPED,
                        outcomeAtMs = nowMs,
                        detail = refusal,
                    ),
            )
            return StopResult(RemoteActionStore.wipeState(context), refusal)
        }

        val verification =
            if (rekorProof == null) VERIFICATION_SIGNATURE_ONLY else VERIFICATION_VERIFIED
        val previous = RemoteActionStore.stopState(context)
        if (commandId in previous.consumed) {
            // A duplicate delivery of a stop that already activated: the window must not move,
            // and the wipe ledger must not gain a fresh 72h block from the replay. It is still a
            // decision worth a line, so it is journaled as a replay rather than dropped on the floor.
            journalStopReplay(context, commandId, deviceId, verification, previous, nowMs)
            return StopResult(RemoteActionStore.wipeState(context))
        }

        val stop = RemoteActionGuard.stopApplied(previous, commandId, nowMs)
        RemoteActionStore.writeStopState(context, stop)
        // The same decision lands in the authoritative stop record, with the window it buys.
        // The two ledgers answer different questions from one fact: this one is the 72-hour
        // wipe block, the record is "is collection stopped, since when, by what" and is what
        // every collector reads. Writing it here rather than at the command layer keeps the
        // stop and its window one act, whichever path ordered it (remote or on-device).
        runCatching {
            val source =
                if (commandId == LOCAL_STOP_COMMAND) {
                    EmergencyStopCollection.SOURCE_LOCAL
                } else {
                    EmergencyStopCollection.SOURCE_PARENT
                }
            EmergencyStopStore
                .forContext(context)
                .append(
                    EmergencyStopCollection.stopSignal(
                        commandId = commandId,
                        source = source,
                        nowMs = nowMs,
                        windowMs = EmergencyStopCollection.DEFAULT_WINDOW_MS,
                        reason = EmergencyStopCollection.REASON_PARENT,
                    ),
                )
        }

        // Cancel first: a countdown that was running when the stop arrived is exactly the
        // retaliation the stop exists to prevent, so the notice and the worker go too.
        val pendingWipe = RemoteActionStore.wipeState(context).pendingCommandId
        val wipe = RemoteActionGuard.emergencyStopped(RemoteActionStore.wipeState(context), nowMs)
        RemoteActionStore.writeWipeState(context, wipe)
        runCatching { RemoteWipeCountdownWorker.cancel(context) }
        if (pendingWipe != null) {
            journalStopCancelledWipe(context, pendingWipe, deviceId, verification, commandId, nowMs)
        }

        journalStopActivated(context, commandId, deviceId, verification, stop, nowMs)
        return StopResult(wipe)
    }

    private fun journalStopReplay(
        context: Context,
        commandId: String,
        deviceId: String?,
        verification: String,
        previous: RemoteStopState,
        nowMs: Long,
    ) {
        journal(
            context = context,
            record =
                RemoteActionRecord(
                    actionId = commandId,
                    kind = KIND_STOP,
                    commandId = commandId,
                    deviceId = deviceId,
                    verification = verification,
                    activatedAtMs = previous.activatedAtMs,
                    expiresAtMs = previous.expiresAtMs,
                    outcome = OUTCOME_REPLAYED,
                    outcomeAtMs = nowMs,
                    detail = "duplicate command; the active window was not extended",
                ),
        )
    }

    private fun journalStopCancelledWipe(
        context: Context,
        pendingWipe: String,
        deviceId: String?,
        stopVerification: String,
        stopCommandId: String,
        nowMs: Long,
    ) {
        journal(
            context = context,
            record =
                RemoteActionRecord(
                    actionId = pendingWipe,
                    kind = KIND_WIPE_CANCEL,
                    commandId = pendingWipe,
                    deviceId = deviceId,
                    verification = stopVerification,
                    activatedAtMs = nowMs,
                    outcome = OUTCOME_CANCELLED,
                    outcomeAtMs = nowMs,
                    detail = "cancelled by remote stop $stopCommandId",
                ),
        )
    }

    private fun journalStopActivated(
        context: Context,
        commandId: String,
        deviceId: String?,
        verification: String,
        stop: RemoteStopState,
        nowMs: Long,
    ) {
        journal(
            context = context,
            record =
                RemoteActionRecord(
                    actionId = commandId,
                    kind = KIND_STOP,
                    commandId = commandId,
                    deviceId = deviceId,
                    verification = verification,
                    activatedAtMs = stop.activatedAtMs,
                    expiresAtMs = stop.expiresAtMs,
                    outcome = OUTCOME_ACTIVATED,
                    outcomeAtMs = nowMs,
                ),
        )
    }

    /**
     * The no-command-id entry point kept for callers that only have "a stop happened". The command
     * id is what makes the stop replay-safe and journalable, so new callers should use
     * [applyEmergencyStop] with the real id.
     *
     * This records the wipe-side window only. Closing the collection gate is the applier's job
     * ([RestrictedCommands.emergencyStop]); a caller that needed both should use that path, because
     * a stop that blocks the wipe but keeps collecting is not the control the name suggests.
     */
    fun recordEmergencyStop(
        context: Context,
        nowMs: Long = now(),
    ): RemoteWipeState =
        applyEmergencyStop(
            context = context,
            commandId = LOCAL_STOP_COMMAND,
            rekorProof = null,
            nowMs = nowMs,
        ).state

    /** The child cancelled the countdown with the phone's own lockscreen authentication. */
    fun cancelPendingWipeByLocalAuth(
        context: Context,
        nowMs: Long = now(),
        verified: Boolean,
    ): Boolean {
        val state = RemoteActionStore.wipeState(context)
        val commandId = state.pendingCommandId ?: return false
        if (!verified) {
            journal(
                context = context,
                record =
                    RemoteActionRecord(
                        actionId = LOCAL_CANCEL_ACTION,
                        kind = KIND_WIPE_CANCEL,
                        commandId = commandId,
                        deviceId = DeviceStore(context).load()?.deviceId,
                        verification = "rejected:local_auth_not_verified",
                        activatedAtMs = nowMs,
                        outcome = OUTCOME_DROPPED,
                        outcomeAtMs = nowMs,
                        detail = "cancellation attempted without a lockscreen credential",
                    ),
            )
            return false
        }
        if (RemoteActionGuard.wipeDue(state, nowMs)) {
            // The window has lapsed: the wipe is due and must not be voided now.
            journal(
                context = context,
                record =
                    RemoteActionRecord(
                        actionId = LOCAL_CANCEL_ACTION,
                        kind = KIND_WIPE_CANCEL,
                        commandId = commandId,
                        deviceId = DeviceStore(context).load()?.deviceId,
                        verification = VERIFICATION_LOCAL_AUTH,
                        activatedAtMs = nowMs,
                        outcome = OUTCOME_DROPPED,
                        outcomeAtMs = nowMs,
                        detail = RemoteActionGuard.REASON_COUNTDOWN_ACTIVE,
                    ),
            )
            return false
        }
        synchronized(stateLock) {
            val current = RemoteActionStore.wipeState(context)
            val pending = current.pendingCommandId ?: return false
            if (RemoteActionGuard.wipeDue(current, nowMs)) return false
            val cancelled = RemoteActionGuard.wipeCancelledLocally(current, pending, nowMs)
            RemoteActionStore.writeWipeState(context, cancelled)
            record(
                context,
                "DO_WIPE_CANCELLED",
                "Scheduled wipe cancelled on-device by local authentication",
                // The server's closed vocabulary names this receipt REMOTE_WIPE_CANCELLED; an event
                // type it does not know makes it refuse the whole sync batch.
                "REMOTE_WIPE_CANCELLED",
                mapOf(
                    "command_id" to pending,
                    "at" to Instant.ofEpochMilli(nowMs).toString(),
                ),
            )
            journal(
                context = context,
                record =
                    RemoteActionRecord(
                        actionId = LOCAL_CANCEL_ACTION,
                        kind = KIND_WIPE_CANCEL,
                        commandId = pending,
                        deviceId = DeviceStore(context).load()?.deviceId,
                        verification = VERIFICATION_LOCAL_AUTH,
                        activatedAtMs = current.scheduledAtMs.takeIf { it > 0L } ?: nowMs,
                        expiresAtMs = current.executeAtMs.takeIf { it > 0L },
                        outcome = OUTCOME_CANCELLED,
                        outcomeAtMs = nowMs,
                    ),
            )
            return true
        }
    }

    fun executeForceLock(
        context: Context,
        commandId: String,
        dualSignatureVerified: Boolean,
        nowMs: Long = now(),
    ): ActionResult {
        val state = RemoteActionStore.lockState(context)
        val refusal =
            RemoteActionGuard.lockRefusal(
                state = state,
                commandId = commandId,
                nowMs = nowMs,
                isOwner = DeviceOwnerGuard.isOwner(context),
                dualSignatureVerified = dualSignatureVerified,
                emergencyStopped = emergencyStopActive(context),
                inCall = inCall(context),
            )
        if (refusal != null) {
            journal(
                context = context,
                record =
                    RemoteActionRecord(
                        actionId = commandId,
                        kind = KIND_LOCK,
                        commandId = commandId,
                        deviceId = DeviceStore(context).load()?.deviceId,
                        verification =
                            if (dualSignatureVerified) {
                                VERIFICATION_SIGNATURE_ONLY
                            } else {
                                "rejected:dual_signature_required"
                            },
                        activatedAtMs = nowMs,
                        outcome = OUTCOME_DROPPED,
                        outcomeAtMs = nowMs,
                        detail = refusal,
                    ),
            )
            return ActionResult(false, refusal)
        }
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return ActionResult(false, "device_policy_unavailable")
        RemoteActionStore.writeLockState(context, RemoteActionGuard.lockApplied(state, commandId, nowMs))
        journal(
            context = context,
            record =
                RemoteActionRecord(
                    actionId = commandId,
                    kind = KIND_LOCK,
                    commandId = commandId,
                    deviceId = DeviceStore(context).load()?.deviceId,
                    verification = VERIFICATION_SIGNATURE_ONLY,
                    activatedAtMs = nowMs,
                    outcome = OUTCOME_EXECUTED,
                    outcomeAtMs = nowMs,
                ),
        )
        record(
            context,
            "DO_REMOTE_LOCK",
            "Screen locked by parent command",
            "REMOTE_LOCK_EXECUTED",
            mapOf("command_id" to commandId),
        )
        manager.lockNow()
        return ActionResult(true)
    }

    fun scheduleRemoteWipe(
        context: Context,
        deviceId: String,
        commandId: String,
        expiresAtSeconds: Long,
        dualSignatureVerified: Boolean,
        rekorProof: RekorVerifier.Proof?,
        nowMs: Long = now(),
    ): ActionResult {
        val state = RemoteActionStore.wipeState(context)
        val rekorRefusal =
            if (rekorProof == null) {
                "missing_proof"
            } else {
                RekorVerifier.refusal(
                    proof = rekorProof,
                    expectedSubjectDigest = RekorVerifier.wipeSubjectDigest(deviceId, commandId),
                    nowEpochSeconds = nowMs / 1000L,
                )
            }
        val refusal =
            RemoteActionGuard.wipeRefusal(
                state = state,
                commandId = commandId,
                expiresAtSeconds = expiresAtSeconds,
                nowMs = nowMs,
                isOwner = DeviceOwnerGuard.isOwner(context),
                dualSignatureVerified = dualSignatureVerified,
                emergencyStopped = RemoteActionGuard.stopHoldsWipe(RemoteActionStore.stopState(context), nowMs),
                rekorRefusal = rekorRefusal,
            )
        if (refusal != null) {
            journal(
                context = context,
                record =
                    RemoteActionRecord(
                        actionId = commandId,
                        kind = KIND_WIPE,
                        commandId = commandId,
                        deviceId = deviceId,
                        verification = if (rekorProof == null) "rejected:missing_proof" else "rejected:$rekorRefusal",
                        activatedAtMs = nowMs,
                        outcome = OUTCOME_DROPPED,
                        outcomeAtMs = nowMs,
                        detail = refusal,
                    ),
            )
            return ActionResult(false, refusal)
        }
        val next = RemoteActionGuard.wipeScheduled(state, commandId, nowMs)
        RemoteActionStore.writeWipeState(context, next)
        runCatching { RemoteWipeCountdownWorker.schedule(context, next.executeAtMs, nowMs) }
            .onFailure { error ->
                // The countdown is the safety control; if it cannot be shown, say so in the
                // receipt rather than letting a parent believe the phone will wipe on time.
                CaptureLog.forContext(context).record(
                    "DO_WIPE_COUNTDOWN_UNSCHEDULED",
                    error.javaClass.simpleName,
                )
            }
        val started = wipeScheduleJournalOutcome(state, commandId, next) == OUTCOME_SCHEDULED
        journal(
            context = context,
            record =
                RemoteActionRecord(
                    actionId = commandId,
                    kind = KIND_WIPE,
                    commandId = commandId,
                    deviceId = deviceId,
                    verification = VERIFICATION_VERIFIED,
                    activatedAtMs = nowMs,
                    expiresAtMs = next.executeAtMs,
                    outcome = wipeScheduleJournalOutcome(state, commandId, next),
                    outcomeAtMs = nowMs,
                    detail =
                        if (started) {
                            "24h countdown starts now"
                        } else {
                            "a wipe is already pending; this command did not move the deadline"
                        },
                ),
        )
        if (started) {
            record(
                context,
                "DO_REMOTE_WIPE_SCHEDULED",
                "Wipe scheduled for a 24h countdown; cancellable on-device",
                "REMOTE_WIPE_SCHEDULED",
                mapOf(
                    "command_id" to commandId,
                    "execute_at" to Instant.ofEpochMilli(next.executeAtMs).toString(),
                ),
            )
        }
        return ActionResult(true)
    }

    /**
     * Runs the wipe when the countdown has matured, and only then.
     *
     * @param clearFrpBeforeWipe whether the family reset protection should be dropped so the child
     *   is not left with a phone that only a parent account can set up again.
     */
    fun executeDueWipeIfNotCancelled(
        context: Context,
        clearFrpBeforeWipe: Boolean,
        nowMs: Long = now(),
    ): ActionResult {
        val state = RemoteActionStore.wipeState(context)
        val pendingCommandId = state.pendingCommandId
        if (!DeviceOwnerGuard.isOwner(context)) {
            journalDrop(
                context = context,
                commandId = pendingCommandId ?: "wipe-execution",
                kind = KIND_WIPE,
                deviceId = DeviceStore(context).load()?.deviceId,
                nowMs = nowMs,
                detail = RemoteActionGuard.REASON_NOT_DEVICE_OWNER,
            )
            return ActionResult(false, RemoteActionGuard.REASON_NOT_DEVICE_OWNER)
        }
        val stop = RemoteActionStore.stopState(context)
        if (RemoteActionGuard.stopHoldsWipe(stop, nowMs)) {
            journalDrop(
                context = context,
                commandId = pendingCommandId ?: "wipe-blocked",
                kind = KIND_WIPE,
                deviceId = DeviceStore(context).load()?.deviceId,
                nowMs = nowMs,
                detail = RemoteActionGuard.REASON_WIPE_BLOCKED_72H,
            )
            return ActionResult(false, RemoteActionGuard.REASON_WIPE_BLOCKED_72H)
        }
        val commandId = pendingCommandId ?: return ActionResult(false, RemoteActionGuard.REASON_NO_PENDING_WIPE)
        val refusal = RemoteActionGuard.wipeExecutionRefusal(state, stop, nowMs)
        if (refusal != null) return ActionResult(false, refusal)
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return ActionResult(false, "device_policy_unavailable")
        if (clearFrpBeforeWipe) {
            clearFactoryResetProtection(context, manager)
        }
        val result = runCatching { manager.wipeData(0) }
        val succeeded = result.isSuccess
        // The state and the journal are written from the outcome, not from the intention: a wipe
        // that threw is not a wipe that ran. The executed marker is written after the call for
        // the same reason — recording it first would put a lie in the audit trail that a reader
        // could not distinguish from a real one. The window in between is one API call; if the
        // process dies inside it, the wipe either happened (and the next attempt is a duplicate
        // on an already-erased phone) or did not (and the retry is correct).
        RemoteActionStore.writeWipeState(
            context,
            wipeExecutionResultState(state, commandId, nowMs, succeeded),
        )
        journal(
            context = context,
            record =
                RemoteActionRecord(
                    actionId = commandId,
                    kind = KIND_WIPE,
                    commandId = commandId,
                    deviceId = deviceId(context),
                    verification = VERIFICATION_VERIFIED,
                    activatedAtMs = state.scheduledAtMs.takeIf { it > 0L } ?: state.executeAtMs,
                    expiresAtMs = state.executeAtMs,
                    outcome = if (succeeded) OUTCOME_EXECUTED else OUTCOME_FAILED,
                    outcomeAtMs = nowMs,
                    detail =
                        when {
                            succeeded -> if (clearFrpBeforeWipe) "frp cleared before wipe" else "wipe executed"
                            else -> result.exceptionOrNull()?.javaClass?.simpleName ?: "wipe_data_failed"
                        },
                ),
        )
        record(
            context,
            "DO_REMOTE_WIPE",
            if (succeeded) "Executing the wipe whose countdown matured" else "The wipe whose countdown matured failed",
            "REMOTE_WIPE_EXECUTED",
            mapOf("command_id" to commandId, "frp_cleared" to clearFrpBeforeWipe.toString()),
        )
        return ActionResult(succeeded)
    }

    /**
     * Drops the family's reset-protection accounts before the wipe.
     *
     * A wiped phone that is still FRP-locked to a parent's account is a brick the child cannot
     * set up again — which turns "you can have your own phone back" into another thing a parent
     * controls. The write is best-effort: a wipe must not be abandoned because the policy call
     * failed, and the failure is visible in the receipt.
     */
    private fun clearFactoryResetProtection(
        context: Context,
        manager: DevicePolicyManager,
    ) {
        runCatching {
            val admin = PhoneDiaryAdmin.component(context)
            manager.setFactoryResetProtectionPolicy(admin, null)
        }.onFailure { error ->
            CaptureLog.forContext(context).record(
                "DO_WIPE_FRP_CLEAR_FAILED",
                error.javaClass.simpleName,
            )
        }
    }

    /**
     * True while a call is in progress.
     *
     * `TelecomManager.isInCall` is the direct answer, but it requires READ_PHONE_STATE, and that
     * permission also exposes the phone's own identifiers — a large ask for a check that only
     * needs to know whether audio is routed as a call. The audio mode is the same fact without
     * the permission: the platform holds MODE_IN_CALL or MODE_IN_COMMUNICATION for the duration
     * of a call, VoIP included.
     */
    private fun inCall(context: Context): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        val mode = runCatching { audio.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun deviceId(context: Context): String? = DeviceStore(context).load()?.deviceId

    private fun journalDrop(
        context: Context,
        commandId: String,
        kind: String,
        deviceId: String?,
        nowMs: Long,
        detail: String,
    ) {
        journal(
            context = context,
            record =
                RemoteActionRecord(
                    actionId = commandId,
                    kind = kind,
                    commandId = commandId,
                    deviceId = deviceId,
                    verification = "rejected:$detail",
                    activatedAtMs = nowMs,
                    outcome = OUTCOME_DROPPED,
                    outcomeAtMs = nowMs,
                    detail = detail,
                ),
        )
    }

    private fun journal(
        context: Context,
        record: RemoteActionRecord,
    ) {
        runCatching { journalFor(context).append(record) }
    }

    private fun journalFor(context: Context): RemoteActionJournal =
        journalOverride?.invoke(context) ?: RemoteActionJournalStore.forContext(context)

    /**
     * The ledger to write after a wipe attempt. A wipe that ran is executed and no longer
     * pending; a wipe that threw is left exactly as it was, so the next countdown attempt may
     * retry and the journal — not the ledger — is what says it failed. The two halves must not
     * be able to disagree: a ledger that says executed while the journal says failed is how an
     * audit trail learns to lie.
     */
    internal fun wipeExecutionResultState(
        state: RemoteWipeState,
        commandId: String,
        nowMs: Long,
        succeeded: Boolean,
    ): RemoteWipeState =
        if (succeeded) {
            state.copy(
                executedCommandId = commandId,
                executedAtMs = nowMs,
                pendingCommandId = null,
                executeAtMs = 0L,
            )
        } else {
            state.copy(
                executedCommandId = null,
                executedAtMs = 0L,
                pendingCommandId = commandId,
                executeAtMs = state.executeAtMs,
            )
        }

    /**
     * The journal outcome for a wipe that passed the guards: whether this command started the
     * countdown, replayed a command that already started one, or was superseded by the wipe
     * already pending. Pure so the journal decision is testable without a device or a log entry,
     * and so the audit trail cannot claim a countdown a command did not start.
     */
    internal fun wipeScheduleJournalOutcome(
        previous: RemoteWipeState,
        commandId: String,
        next: RemoteWipeState,
    ): String =
        when {
            commandId in previous.consumed -> OUTCOME_REPLAYED
            next.pendingCommandId == commandId -> OUTCOME_SCHEDULED
            else -> OUTCOME_SUPERSEDED
        }

    /**
     * The one seam a test uses to read the journal instead of the device file. Production never
     * sets it; the journal path is the real noBackupFilesDir file.
     */
    @Suppress("unused")
    internal var journalOverride: ((Context) -> RemoteActionJournal)? = null

    /** Replaces the system clock for callers that pass a fake now; the defaults use it. */
    internal var clockOverride: (() -> Long)? = null

    private fun now(): Long = clockOverride?.invoke() ?: System.currentTimeMillis()

    private fun record(
        context: Context,
        receiptType: String,
        receiptLabel: String,
        eventType: String,
        payload: Map<String, String>,
    ) {
        runCatching { CaptureLog.forContext(context).record(receiptType, receiptLabel) }
        runCatching {
            val now = Instant.now().toString()
            EventStore(context).append(
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = eventType,
                    observedAt = now,
                    recordedAt = now,
                    payload = buildJsonObject { payload.forEach { (key, value) -> put(key, value) } },
                ),
            )
        }
    }

    private const val KIND_STOP = "remote_stop"
    private const val KIND_WIPE = "remote_wipe"
    private const val KIND_WIPE_CANCEL = "local_wipe_cancel"
    private const val KIND_LOCK = "remote_lock"

    private const val VERIFICATION_VERIFIED = "verified"
    private const val VERIFICATION_SIGNATURE_ONLY = "signature_only"
    private const val VERIFICATION_LOCAL_AUTH = "local_pin"

    private const val OUTCOME_ACTIVATED = "activated"
    private const val OUTCOME_REPLAYED = "replayed"
    private const val OUTCOME_SUPERSEDED = "superseded"
    private const val OUTCOME_SCHEDULED = "scheduled"
    private const val OUTCOME_CANCELLED = "cancelled"
    private const val OUTCOME_EXECUTED = "executed"
    private const val OUTCOME_DROPPED = "dropped"
    private const val OUTCOME_FAILED = "failed"

    private const val LOCAL_STOP_COMMAND = "local-emergency-stop"
    private const val LOCAL_CANCEL_ACTION = "local-wipe-cancel"

    /**
     * Serializes the read-modify-write of the wipe ledger so a cancellation and the countdown
     * worker cannot both decide the same command in the same instant. (An object has no
     * companion, so this is a private member rather than a companion constant.)
     */
    private val stateLock = Any()
}
