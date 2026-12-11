package com.jeffers.phonediary.sync

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.admin.DeviceOwnerUnenroller
import com.jeffers.phonediary.admin.LostMode
import com.jeffers.phonediary.apps.QuarantineController
import com.jeffers.phonediary.backup.BackupService
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.OverrideStore
import com.jeffers.phonediary.data.OverrideWindow
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.guard.UsageLedger
import com.jeffers.phonediary.notifications.ParentUpdateNotifier
import com.jeffers.phonediary.update.SilentUpdaterWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant

/**
 * Collects and applies the commands the family has queued for this device.
 *
 * Every command is acknowledged explicitly — applied or rejected — because the
 * server treats "delivered" as "seen", not "done". A parent who grants bonus
 * time should be able to see that the phone acted on it, rather than guessing
 * from a usage chart.
 *
 * A kind this build does not implement is rejected with `unsupported` rather than
 * silently dropped, so an unimplemented command shows up as a refusal instead of
 * a mystery on the parent's side.
 */
object CommandApplier {
    sealed interface Outcome {
        /**
         * @param refreshPolicy set when a `policy_refresh` arrived: the worker
         *   should re-fetch the policy so a parent's "send it now" takes effect
         *   this cycle rather than the next.
         */
        data class Applied(
            val commands: Int,
            val refreshPolicy: Boolean = false,
        ) : Outcome

        data class Failed(
            val reason: String,
        ) : Outcome

        data object Nothing : Outcome
    }

    private data class CommandResult(
        val applied: Boolean = false,
        val refreshPolicy: Boolean = false,
        val error: String? = null,
    )

    suspend fun apply(
        api: PhoneDiaryApi,
        bonuses: BonusStore,
        pauses: PauseStore,
        context: Context,
    ): Outcome {
        val commands = api.fetchCommands()
        if (commands.isEmpty()) return Outcome.Nothing

        // One ledger for the batch: a grant's floor is measured against usage at the
        // moment the parent said yes.
        val usage = UsageLedger(context)
        var applied = 0
        var lastError: String? = null
        var refreshPolicy = false

        commands.forEach { command ->
            val result = applyOne(api, bonuses, pauses, usage, context, command)
            if (result.applied && requiresGovernanceReconcile(command["kind"]?.jsonPrimitive?.contentOrNull)) {
                runCatching {
                    com.jeffers.phonediary.admin.DeviceOwnerPackageController
                        .reconcile(context)
                }.onFailure { error ->
                    Log.w(TAG, "native governance reconciliation failed after command", error)
                }
            }
            if (result.applied) applied++
            if (result.refreshPolicy) refreshPolicy = true
            if (result.error != null) lastError = result.error
        }

        return if (applied > 0) {
            Outcome.Applied(applied, refreshPolicy)
        } else {
            Outcome.Failed(lastError ?: "no commands applied")
        }
    }

    private suspend fun applyOne(
        api: PhoneDiaryApi,
        bonuses: BonusStore,
        pauses: PauseStore,
        usage: UsageLedger,
        context: Context,
        command: JsonObject,
    ): CommandResult {
        val id = command["command_id"]?.jsonPrimitive?.contentOrNull
        val kind = command["kind"]?.jsonPrimitive?.contentOrNull
        if (id == null || kind == null) return CommandResult(error = "malformed command")

        return when (kind) {
            "bonus_time" -> applyBonusTime(api, bonuses, usage, context, id, command)
            "override_allow", "OVERRIDE_ALLOW_PACKAGE" -> applyOverride(api, context, id, command)
            "lost_mode", "LOST_MODE" -> applyLostMode(api, context, id, command)
            "pause" -> applyPause(api, pauses, context, id, command)
            "resume" -> applyResume(api, pauses, context, id)
            "policy_refresh" -> {
                // The device already fetches the policy every cycle; this asks for it now.
                api.ackCommand(id, "applied", null)
                CommandResult(applied = true, refreshPolicy = true)
            }
            "check_update", "CHECK_UPDATE" -> {
                SilentUpdaterWorker.enqueueNow(context)
                api.ackCommand(id, "applied", null)
                CommandResult(applied = true)
            }
            "unenroll_device_owner", "UNENROLL_DEVICE_OWNER" -> applyUnenroll(api, context, id, command)
            "reset_device" -> applyReset(api, context, id)
            else -> rejectUnsupported(api, id, kind)
        }
    }

    private fun applyBonusTime(
        api: PhoneDiaryApi,
        bonuses: BonusStore,
        usage: UsageLedger,
        context: Context,
        id: String,
        command: JsonObject,
    ): CommandResult {
        val payload = command["payload"] as? JsonObject
        val packageName = payload?.get("package")?.jsonPrimitive?.contentOrNull
        val minutes =
            payload
                ?.get("minutes")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toIntOrNull()
        if (packageName == null || minutes == null || minutes <= 0) {
            api.ackCommand(id, "rejected", "malformed_payload")
            return CommandResult(error = "bonus_time without package or minutes")
        }
        bonuses.addGrant(
            packageName = packageName,
            minutes = minutes,
            usedSeconds = usage.secondsToday(packageName),
        )
        // The grant is live on the phone before the server hears about it, so the
        // notice follows the grant rather than the acknowledgement: a failed ack
        // must not hide a minute the child already has.
        notifyParentUpdate("bonus_time") {
            ParentUpdateNotifier.bonusTime(context, packageName, minutes)
        }
        api.ackCommand(id, "applied", null)
        return CommandResult(applied = true)
    }

    /**
     * Lost Mode: lock the phone and leave a return instruction on its lock screen.
     *
     * Two commands in one kind — `enabled` true engages, false puts the everyday line back —
     * because a parent looking for a phone does not want to hunt for a second button to
     * undo it. The contact comes from the signed policy, never from the command payload: a
     * command is a live message, and the number a finder is told to call should be the one
     * the family published.
     */
    private fun applyLostMode(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
        command: JsonObject,
    ): CommandResult {
        val payload = command["payload"] as? JsonObject
        val rawEnabled = payload?.get("enabled")?.jsonPrimitive?.contentOrNull
        val enabled = rawEnabled?.toBooleanStrictOrNull() ?: true
        val stored = PolicyStore(context).load()
        val policy = stored?.let { record -> ManagedDevicePolicy.fromBody(record.body) }
        val contact = policy?.iceContact
        if (enabled && !LostMode.engage(context, contact)) {
            api.ackCommand(id, "rejected", "not_device_owner")
            return CommandResult(error = "lost_mode needs a Device Owner")
        }
        if (!enabled) LostMode.clear(context, contact)
        CaptureLog.forContext(context).record(
            if (enabled) "LOST_MODE_ENGAGED" else "LOST_MODE_CLEARED",
            if (enabled) "the lock screen says this phone is lost" else "the lock screen is back to normal",
        )
        api.ackCommand(id, "applied", null)
        return CommandResult(applied = true)
    }

    /**
     * A parent's time-boxed yes for one app.
     *
     * The window is stored on the phone, so it survives a reboot and closes without a
     * network round trip; nothing is added to today's usage, which is what makes this
     * different from a bonus. The app is released from quarantine if it was being held,
     * because "you may use this for an hour" and "this is waiting for approval" cannot
     * both be true.
     */
    private fun applyOverride(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
        command: JsonObject,
    ): CommandResult {
        val payload = command["payload"] as? JsonObject
        val packageName = payload?.get("package")?.jsonPrimitive?.contentOrNull
        val minutes =
            payload
                ?.get("minutes")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toIntOrNull()
        if (packageName == null || !PACKAGE_PATTERN.matches(packageName)) {
            api.ackCommand(id, "rejected", "malformed_payload")
            return CommandResult(error = "override without a package")
        }
        val until = OverrideWindow.until(minutes)
        OverrideStore(context).allow(packageName, until)
        runCatching { QuarantineController.override(context, packageName) }
        CaptureLog
            .forContext(context)
            .record("OVERRIDE_ALLOWED", "$packageName ${OverrideWindow.describe(until)}")
        api.ackCommand(id, "applied", null)
        return CommandResult(applied = true)
    }

    private fun applyPause(
        api: PhoneDiaryApi,
        pauses: PauseStore,
        context: Context,
        id: String,
        command: JsonObject,
    ): CommandResult {
        // Time-boxed by the command's own expiry, so a lost resume cannot leave a phone paused
        // forever.
        val until =
            command["expires_at"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
                ?: (System.currentTimeMillis() + DEFAULT_PAUSE_MILLIS)
        pauses.pauseUntil(until)
        notifyParentUpdate("pause") { ParentUpdateNotifier.pause(context, until) }
        api.ackCommand(id, "applied", null)
        return CommandResult(applied = true)
    }

    private fun applyResume(
        api: PhoneDiaryApi,
        pauses: PauseStore,
        context: Context,
        id: String,
    ): CommandResult {
        pauses.resume()
        notifyParentUpdate("resume") { ParentUpdateNotifier.resume(context) }
        api.ackCommand(id, "applied", null)
        return CommandResult(applied = true)
    }

    private fun applyUnenroll(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
        command: JsonObject,
    ): CommandResult {
        val report = DeviceOwnerUnenroller.unenrollRemote(context, command)
        if (report.ownerCleared) {
            api.ackCommand(id, "applied", null)
            return CommandResult(applied = true)
        }
        val error = report.errors.firstOrNull() ?: "unenroll_failed"
        api.ackCommand(id, "rejected", error)
        return CommandResult(error = error)
    }

    private suspend fun applyReset(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
    ): CommandResult {
        // The teardown behind this command clears every preference file, deletes the
        // database and files directories, and drops the pairing — blocking file work that
        // must not run on the caller's dispatcher. A reset is not urgent enough to take
        // the main thread for a second, so it happens on IO.
        val succeeded =
            withContext(Dispatchers.IO) {
                resetDevice(
                    commandId = id,
                    acknowledge = { commandId, state, reason -> api.ackCommand(commandId, state, reason) },
                    wipeLocalState = { BackupService(context).wipeLocalState() },
                    clearDeviceStore = {
                        DeviceStore(context).clear()
                        check(DeviceStore(context).load() == null) { "device store still paired after reset" }
                    },
                    cancelSync = {
                        com.jeffers.phonediary.sync.SyncScheduler
                            .cancelAll(context)
                    },
                )
            }
        if (succeeded) {
            Log.i(TAG, "reset_device applied: local state and pairing cleared")
            return CommandResult(applied = true)
        }
        Log.w(TAG, "reset_device rejected: local reset did not complete")
        return CommandResult(error = "reset_failed")
    }

    private fun rejectUnsupported(
        api: PhoneDiaryApi,
        id: String,
        kind: String,
    ): CommandResult {
        // Reporting an unimplemented command is better than pretending it was applied.
        api.ackCommand(id, "rejected", "unsupported")
        return CommandResult(error = "unsupported command: $kind")
    }

    internal fun requiresGovernanceReconcile(kind: String?): Boolean =
        kind == "bonus_time" ||
            kind == "pause" ||
            kind == "resume" ||
            kind == "override_allow" ||
            kind == "OVERRIDE_ALLOW_PACKAGE"

    /** The package shape the server and the policy parser share. */
    private val PACKAGE_PATTERN = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+")

    /** One hour, matching the default TTL used when a parent issues a pause. */
    private const val DEFAULT_PAUSE_MILLIS = 60 * 60 * 1000L

    private const val TAG = "PD_COMMANDS"
}

/**
 * A notice is a courtesy, never a precondition: a phone that cannot post must still
 * apply and acknowledge the command, so a denied permission or an OEM quirk cannot
 * turn a granted minute into a failed grant.
 */
private fun notifyParentUpdate(
    kind: String,
    notice: () -> Unit,
) {
    runCatching(notice).onFailure { error ->
        Log.w("PD_COMMANDS", "$kind applied but its parent-update notice could not be posted", error)
    }
}

internal fun resetDevice(
    commandId: String,
    acknowledge: (String, String, String?) -> Unit,
    wipeLocalState: () -> Unit,
    clearDeviceStore: () -> Unit,
    cancelSync: () -> Unit,
): Boolean {
    val cleanup =
        runCatching {
            wipeLocalState()
            clearDeviceStore()
            cancelSync()
        }
    cleanup.exceptionOrNull()?.let { error ->
        Log.w("PD_COMMANDS", "reset_device local cleanup failed", error)
        runCatching { acknowledge(commandId, "rejected", "reset_failed") }
            .onFailure { ackError ->
                Log.w("PD_COMMANDS", "reset_device rejection acknowledgement failed", ackError)
            }
        return false
    }

    val acknowledgement = runCatching { acknowledge(commandId, "applied", null) }
    acknowledgement.exceptionOrNull()?.let { error ->
        Log.w("PD_COMMANDS", "reset_device applied acknowledgement failed", error)
        return false
    }
    return true
}
