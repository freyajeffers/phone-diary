package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.media.AudioManager
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * The two remote actions a Device Owner phone can be made to perform: lock, and wipe
 * (R9-CR-03, R10-ADV8-04).
 *
 * The rules live in [RemoteActionGuard] as pure transitions and the ledgers in
 * [RemoteActionStore]; this class is the part that talks to Android and to the phone's own
 * receipts. Three properties are worth stating in one place:
 *
 * - **nothing here fires on an unverified command.** The caller passes
 *   `dualSignatureVerified`, and it is only ever true when `CommandApplier` accepted the signed
 *   envelope — a forged row cannot lock or wipe a phone;
 * - **a wipe is a countdown, not an act.** It is scheduled 24 hours out, shown on the phone, and
 *   cancellable with the child's own lockscreen authentication. `executeDueWipeIfNotCancelled` is
 *   the only path to `wipeData`;
 * - **an emergency stop buys 72 hours.** `recordEmergencyStop` both cancels a pending countdown
 *   and blocks any new one, and the block is checked again at execution time, so a wipe scheduled
 *   before the stop cannot fire through it.
 */
object DeviceOwnerRemoteActions {
    data class ActionResult(
        val executed: Boolean,
        val error: String? = null,
    )

    /** True while collection is stopped, which is what "an emergency stop is active" means. */
    fun emergencyStopActive(context: Context): Boolean = !CollectionGateStore.isOpen(context)

    /**
     * The phone was told to stop collecting: cancel any pending wipe and refuse new ones for 72h.
     *
     * Cancelling first is deliberate. A countdown that was already running when the stop arrived
     * is exactly the retaliation the stop exists to prevent.
     */
    fun recordEmergencyStop(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): RemoteWipeState {
        val state = RemoteActionGuard.emergencyStopped(RemoteActionStore.wipeState(context), nowMs)
        RemoteActionStore.writeWipeState(context, state)
        // A countdown that is running while collection is stopped would be the retaliation the
        // stop exists to prevent, so the notice and the worker go too.
        runCatching { RemoteWipeCountdownWorker.cancel(context) }
        return state
    }

    /** The child cancelled the countdown with the phone's own lockscreen authentication. */
    fun cancelPendingWipeByLocalAuth(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val state = RemoteActionStore.wipeState(context)
        val commandId = state.pendingCommandId ?: return false
        RemoteActionStore.writeWipeState(context, RemoteActionGuard.wipeCancelledLocally(state))
        record(
            context,
            "DO_WIPE_CANCELLED",
            "Scheduled wipe cancelled on-device by local authentication",
            // The server's closed vocabulary names this receipt REMOTE_WIPE_CANCELLED; an event
            // type it does not know makes it refuse the whole sync batch.
            "REMOTE_WIPE_CANCELLED",
            mapOf("command_id" to commandId, "at" to Instant.ofEpochMilli(nowMs).toString()),
        )
        return true
    }

    fun executeForceLock(
        context: Context,
        commandId: String,
        dualSignatureVerified: Boolean,
        nowMs: Long = System.currentTimeMillis(),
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
        if (refusal != null) return ActionResult(false, refusal)
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return ActionResult(false, "device_policy_unavailable")
        RemoteActionStore.writeLockState(context, RemoteActionGuard.lockApplied(state, commandId, nowMs))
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
        nowMs: Long = System.currentTimeMillis(),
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
                emergencyStopped = emergencyStopActive(context),
                rekorRefusal = rekorRefusal,
            )
        if (refusal != null) return ActionResult(false, refusal)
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
        nowMs: Long = System.currentTimeMillis(),
    ): ActionResult {
        if (!DeviceOwnerGuard.isOwner(context)) return ActionResult(false, RemoteActionGuard.REASON_NOT_DEVICE_OWNER)
        val state = RemoteActionStore.wipeState(context)
        val commandId = state.pendingCommandId ?: return ActionResult(false, RemoteActionGuard.REASON_NO_PENDING_WIPE)
        if (!RemoteActionGuard.wipeDue(state, nowMs)) {
            return ActionResult(false, RemoteActionGuard.REASON_COUNTDOWN_ACTIVE)
        }
        if (RemoteActionGuard.wipeBlocked(state, nowMs) || emergencyStopActive(context)) {
            return ActionResult(false, RemoteActionGuard.REASON_WIPE_BLOCKED_72H)
        }
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return ActionResult(false, "device_policy_unavailable")
        if (clearFrpBeforeWipe) {
            clearFactoryResetProtection(context, manager)
        }
        RemoteActionStore.writeWipeState(context, RemoteActionGuard.wipeCancelledLocally(state))
        record(
            context,
            "DO_REMOTE_WIPE",
            "Executing the wipe whose countdown matured",
            "REMOTE_WIPE_EXECUTED",
            mapOf("command_id" to commandId, "frp_cleared" to clearFrpBeforeWipe.toString()),
        )
        manager.wipeData(0)
        return ActionResult(true)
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
}
