package com.jeffers.phonediary.sync

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.admin.DeviceOwnerUnenroller
import com.jeffers.phonediary.backup.BackupService
import com.jeffers.phonediary.data.CommandEnvelope
import com.jeffers.phonediary.data.CustodyLatch
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyAcceptance
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.guard.UsageLedger
import com.jeffers.phonediary.notifications.ParentUpdateNotifier
import com.jeffers.phonediary.security.TrustedClock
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

    internal data class CommandResult(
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
            val result =
                runCatching { applyOne(api, bonuses, pauses, usage, context, command) }
                    .getOrElse { error ->
                        Log.e(TAG, "command application failed", error)
                        CommandResult(error = "command_failed")
                    }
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
        // A side effect may have completed while its acknowledgement was unavailable. Re-acknowledge
        // the durable applied state without running the side effect a second time.
        if (AppliedCommands.contains(id, context)) {
            safeAckCommand(api, id, "applied", null)
            return CommandResult(applied = true)
        }

        // R8-01. A command is a signed document or it is not applied. The gates run before the
        // kind is dispatched, so no branch below can be reached by a command that failed them.
        val gate = commandGate(command, id, kind, context)
        if (gate is CommandGate.Refused) {
            safeAckCommand(api, id, "rejected", gate.reason)
            return CommandResult(error = gate.reason)
        }
        // The restricted kinds need more than "not refused": they need a signature, whatever the
        // custody state is.
        val signed = gate is CommandGate.Signed

        val outcome =
            when (kind) {
                "bonus_time" -> applyBonusTime(api, bonuses, usage, context, id, command)
                "website_unblock" -> applyWebsiteUnblock(api, context, id, command)
                "override_allow", "OVERRIDE_ALLOW_PACKAGE" -> CommandExtras.applyOverride(api, context, id, command)
                "lost_mode", "LOST_MODE" -> CommandExtras.applyLostMode(api, context, id, command)
                "pause" -> applyPause(api, pauses, context, id, command)
                "resume" -> applyResume(api, pauses, context, id)
                "policy_refresh" -> applyPolicyRefresh(api, id)
                "day_override" -> {
                    val reason = DayOverrideCommand.apply(api, context, id, command)
                    if (reason == null) CommandResult(applied = true) else CommandResult(error = reason)
                }
                "check_update", "CHECK_UPDATE" -> applyUpdateCheck(api, context, id)
                "unenroll_device_owner", "UNENROLL_DEVICE_OWNER" -> applyUnenroll(api, context, id, command)
                "reset_device" -> applyReset(api, context, id)
                RestrictedCommands.KIND_EMERGENCY_STOP ->
                    RestrictedCommands.acknowledge(api, id) {
                        RestrictedCommands.emergencyStop(context, id, signed, command)
                    }
                RestrictedCommands.KIND_RESUME_COLLECTION ->
                    RestrictedCommands.acknowledge(api, id) {
                        RestrictedCommands.resumeCollection(
                            context = context,
                            commandId = id,
                            issuedAtIso = command["issued_at"]?.jsonPrimitive?.contentOrNull,
                            signatureVerified = signed,
                        )
                    }
                RestrictedCommands.KIND_REMOTE_LOCK ->
                    RestrictedCommands.acknowledge(api, id) { RestrictedCommands.remoteLock(context, id, signed) }
                RestrictedCommands.KIND_REMOTE_WIPE ->
                    RestrictedCommands.acknowledge(api, id) {
                        RestrictedCommands.remoteWipe(context, id, command, signed)
                    }
                else -> rejectUnsupported(api, id, kind)
            }
        // Only an applied command is remembered: a rejected one may be legitimately reissued
        // after the reason is fixed, and a replay of it would be refused for the same reason.
        if (outcome.applied) AppliedCommands.remember(id, context)
        return outcome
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
            safeAckCommand(api, id, "rejected", "malformed_payload")
            return CommandResult(error = "bonus_time without package or minutes")
        }
        val today = bonuses.bonusToday(packageName, java.time.ZoneId.systemDefault())
        if (minutes > BONUS_CEILING_MINUTES || today + minutes > BONUS_CEILING_MINUTES) {
            // The audit's number, applied to the day rather than to one grant: two grants of
            // 200 minutes are the same bypass as one of 400.
            safeAckCommand(api, id, "rejected", "bonus_ceiling")
            return CommandResult(error = "bonus_time over the daily ceiling")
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
            ParentUpdateNotifier.notifyBonusTimeApplied(context, minutes, appPackageName = packageName)
        }
        safeAckCommand(api, id, "applied", null)
        return CommandResult(applied = true)
    }

    private fun applyWebsiteUnblock(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
        command: JsonObject,
    ): CommandResult {
        val payload = command["payload"] as? JsonObject
        val rawDomain = payload?.get("domain")?.jsonPrimitive?.contentOrNull
        val domain =
            rawDomain?.let(com.jeffers.phonediary.data.WebFilterPolicy::normalizeDomain)
        if (domain == null || !com.jeffers.phonediary.data.WebFilterPolicy.isValidDomain(domain)) {
            safeAckCommand(api, id, "rejected", "malformed_payload")
            return CommandResult(error = "website_unblock without valid domain")
        }
        com.jeffers.phonediary.data.DomainAllowanceStore(context).allow(domain)
        com.jeffers.phonediary.dns.WebFilterCoordinator.reconcile(context)
        notifyParentUpdate("website_unblock") {
            com.jeffers.phonediary.dns.BlockedDomainNotifier.notifyWebsiteUnblocked(context, domain)
        }
        safeAckCommand(api, id, "applied", null)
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
        // forever — and R8-05 caps any single pause at 24 hours however far out a command row
        // claims to expire. Without the ceiling, a signed-but-typoed or forged-in-transit
        // expiry could hold the phone paused for a year.
        val requestedUntil =
            command["expires_at"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
        // The parent's expiry is absolute, so the phone has to turn it into the window it stores.
        // Measured against a wall clock a child can move, an hour ahead makes the pause already
        // expired and an hour behind makes it last an hour longer; the trusted instant wins when
        // the phone has one, and the wall clock is the fallback when it has none.
        val now = trustedNowOrWall(pauses.clock())
        val until = clampPauseUntil(requestedUntil, now)
        pauses.pauseUntil(until, now)
        notifyParentUpdate("pause") { ParentUpdateNotifier.notifyPaused(context, untilMillis = until) }
        safeAckCommand(api, id, "applied", null)
        return CommandResult(applied = true)
    }

    private fun applyResume(
        api: PhoneDiaryApi,
        pauses: PauseStore,
        context: Context,
        id: String,
    ): CommandResult {
        pauses.resume()
        notifyParentUpdate("resume") { ParentUpdateNotifier.notifyResumed(context) }
        safeAckCommand(api, id, "applied", null)
        return CommandResult(applied = true)
    }

    private fun applyPolicyRefresh(
        api: PhoneDiaryApi,
        id: String,
    ): CommandResult {
        // The device already fetches the policy every cycle; this asks for it now, so an
        // impatient parent does not wait for the next window.
        safeAckCommand(api, id, "applied", null)
        return CommandResult(applied = true, refreshPolicy = true)
    }

    private fun applyUpdateCheck(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
    ): CommandResult {
        com.jeffers.phonediary.update.SilentUpdaterWorker
            .enqueueNow(context)
        safeAckCommand(api, id, "applied", null)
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
            safeAckCommand(api, id, "applied", null)
            return CommandResult(applied = true)
        }
        val error = report.errors.firstOrNull() ?: "unenroll_failed"
        safeAckCommand(api, id, "rejected", error)
        return CommandResult(error = error)
    }

    private suspend fun applyReset(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
    ): CommandResult {
        // R8-06: the acknowledgement is sent after DeviceStore is cleared, so the bearer token
        // it needs travels in a snapshot taken before any local state is wiped.
        val sessionSnapshot = api.session?.copy()
        // The teardown behind this command clears every preference file, deletes the
        // database and files directories, and drops the pairing — blocking file work that
        // must not run on the caller's dispatcher. A reset is not urgent enough to take
        // the main thread for a second, so it happens on IO.
        val succeeded =
            withContext(Dispatchers.IO) {
                resetDevice(
                    commandId = id,
                    acknowledge = { commandId, state, reason ->
                        sessionSnapshot?.let(api::restoreSession)
                        safeAckCommand(api, commandId, state, reason)
                    },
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
        safeAckCommand(api, id, "rejected", "unsupported")
        return CommandResult(error = "unsupported command: $kind")
    }

    /**
     * The three checks every command passes before it can change anything (R8-01).
     *
     * @return a stable rejection code, or null when the command may be applied.
     *
     * A replay is refused unconditionally: a command that was already applied is not a new
     * instruction, whatever it claims. An unsigned command is refused once the family has
     * latched custody, because the latch is the promise that no single party can spend the
     * child's day — and until it is latched the daily ceiling below is what bounds the damage.
     */
    internal fun requiresGovernanceReconcile(kind: String?): Boolean =
        kind == "bonus_time" ||
            kind == "pause" ||
            kind == "resume" ||
            kind == "override_allow" ||
            kind == "OVERRIDE_ALLOW_PACKAGE" ||
            // A snow day switches school Focus Mode off for today, which is a governance
            // decision made outside the policy the last reconcile read.
            kind == "day_override"

    /** One hour, matching the default TTL used when a parent issues a pause. */
    private const val DEFAULT_PAUSE_MILLIS = 60 * 60 * 1000L

    /** R8-05: the longest pause any single command may start, in milliseconds. */
    internal const val MAX_PAUSE_MILLIS = 24 * 60 * 60 * 1000L

    /** R8-01's ceiling: a day of bonus time per app, and per grant. */
    private const val BONUS_CEILING_MINUTES = 240

    private const val TAG = "PD_COMMANDS"
}

/**
 * The instant a command's time window is measured against: the clock's trusted instant when it has
 * one, and the device wall clock only when it does not.
 *
 * A pause's expiry is an absolute instant from the parent, and the phone has to turn it into the
 * remaining window it stores. Against a wall clock a child can move, an hour ahead makes the pause
 * already expired and an hour behind makes it last an hour longer, so the trusted instant wins when
 * the phone has one. A phone with no anchor has no trusted instant; refusing the command there
 * would leave a child unpaused on a Keystore problem rather than paused for the wrong while, so it
 * falls back to the wall clock, which is the same answer as before this change.
 */
internal fun trustedNowOrWall(
    clock: TrustedClock,
    wall: Long = System.currentTimeMillis(),
): Long = clock.trustedNowMillis() ?: wall

/**
 * R8-05: the pause deadline a command row may actually start.
 *
 * A missing expiry keeps the historical one-hour default; anything further than 24 hours
 * from now is clamped to that ceiling. A deadline already in the past is left alone, which
 * makes PauseStore treat it as an ended pause rather than manufacturing a new one.
 */
internal fun clampPauseUntil(
    requestedUntilMillis: Long?,
    nowMillis: Long,
): Long {
    val requested = requestedUntilMillis ?: (nowMillis + 60 * 60 * 1000L)
    val ceiling = nowMillis + CommandApplier.MAX_PAUSE_MILLIS
    return if (requested > ceiling) ceiling else requested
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

/**
 * What the signature gate concluded.
 *
 * A `null` (meaning "no refusal") used to be enough, because every kind treated an unsigned
 * command the same way: tolerated while a family had not latched custody, refused afterwards.
 * The restricted kinds are different — an emergency stop, a lock and a wipe must be signed
 * whatever the custody state is — so the verdict has to travel as a value rather than as the
 * absence of a string.
 */
internal sealed interface CommandGate {
    data object Signed : CommandGate

    data object Unsigned : CommandGate

    data class Refused(
        val reason: String,
    ) : CommandGate
}

internal fun safeAckCommand(
    api: PhoneDiaryApi,
    commandId: String,
    state: String,
    reason: String?,
) {
    runCatching { api.ackCommand(commandId, state, reason) }
        .onFailure { Log.w("PD_COMMAND", "command acknowledgement failed: $commandId", it) }
}

private fun commandGate(
    command: JsonObject,
    commandId: String,
    kind: String,
    context: Context,
): CommandGate {
    if (AppliedCommands.contains(commandId, context)) return CommandGate.Refused("command_replayed")
    val stored = PolicyStore(context).load() ?: return CommandGate.Unsigned
    val deviceId =
        runCatching { DeviceStore(context).load()?.deviceId }.getOrNull()
            ?: return if (CustodyLatch.latched()) {
                CommandGate.Refused("command_unbound")
            } else {
                CommandGate.Unsigned
            }
    val payload = command["payload"] as? JsonObject
    val expected =
        CommandEnvelope.Fields(
            commandId = commandId,
            deviceId = deviceId,
            kind = kind.lowercase(),
            nonce = command["nonce"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            expiresAt = command["expires_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            issuedAt = command["issued_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            payloadSha256 = CommandEnvelope.payloadSha256(payload, PolicyAcceptance::sha256Hex),
            signingKeyId = stored.keyId,
        )
    return when (
        val verdict =
            CommandEnvelope.verify(
                authorization = payload?.get("authorization") as? JsonObject,
                expected = expected,
                pinnedKeyPem = stored.signingKeyPem,
                sha256 = PolicyAcceptance::sha256Hex,
            )
    ) {
        CommandEnvelope.Verification.Verified -> CommandGate.Signed
        is CommandEnvelope.Verification.Refused -> CommandGate.Refused(verdict.reason)
        CommandEnvelope.Verification.Unsigned ->
            if (CustodyLatch.latched()) CommandGate.Refused("command_unsigned") else CommandGate.Unsigned
    }
}

/**
 * The command ids this phone has already applied (R8-01).
 *
 * A signed command can still be replayed: the signature is valid forever, so the queue could
 * deliver the same `command_id` twice — after a re-sync, after a restore, or because somebody
 * kept the row. The ledger is bounded and oldest-first, because the alternative is a prefs file
 * that grows for the life of the phone to remember instructions that expired days ago.
 */
private object AppliedCommands {
    private const val PREFS = "command_ledger"
    private const val KEY = "applied_ids"
    private const val LIMIT = 200

    fun contains(
        commandId: String,
        context: Context,
    ): Boolean = load(context).contains(commandId)

    fun remember(
        commandId: String,
        context: Context,
    ) {
        val kept = load(context) + commandId
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, kept.takeLast(LIMIT).joinToString(","))
            .apply()
    }

    private fun load(context: Context): List<String> =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)
            ?.split(',')
            ?.filter { it.isNotBlank() }
            .orEmpty()
}
