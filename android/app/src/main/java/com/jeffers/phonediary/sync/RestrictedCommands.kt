package com.jeffers.phonediary.sync

import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerRemoteActions
import com.jeffers.phonediary.admin.RekorVerifier
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.EmergencyStopCollection
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PhoneDiaryApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * The commands that change what the phone does with itself: stop collecting, start again, lock,
 * wipe (R9-SM-01, R9-CR-03, R10-ADV8-04).
 *
 * They are kept out of `CommandApplier`'s dispatch body because they share one rule that the
 * other kinds do not: **the signature is mandatory**. A pause that arrived unsigned is still
 * acceptable while a family has not latched custody — the daily cap and the replay ledger stand
 * in. An emergency stop, a lock or a wipe that arrived unsigned is refused outright, because each
 * of them is either a safety action whose whole value is that only a parent could ask for it, or
 * an act that cannot be undone.
 *
 * Each function returns `null` when the command was applied, or the reason it was refused, which
 * the caller sends back as the command's acknowledgement.
 */
internal object RestrictedCommands {
    const val KIND_EMERGENCY_STOP = "emergency_stop_collection"
    const val KIND_RESUME_COLLECTION = "resume_collection"
    const val KIND_REMOTE_LOCK = "remote_lock"
    const val KIND_REMOTE_WIPE = "remote_wipe"

    const val REASON_UNSIGNED = "command_unsigned"

    /**
     * The one rule the four kinds share: an unsigned command of this kind is refused, whatever
     * the family's custody state is.
     *
     * It is a named function rather than a repeated comparison so the rule can be tested without
     * a Context — the Android-bound paths below all start with it.
     */
    internal fun signatureRefusal(signatureVerified: Boolean): String? {
        if (signatureVerified) return null
        return REASON_UNSIGNED
    }

    /**
     * Runs a restricted command and turns its verdict into the acknowledgement a parent sees.
     *
     * `null` from the command means applied; anything else is the reason, and it is sent back
     * rather than swallowed — a lock refused because a call is in progress is a thing a parent
     * should be able to read.
     */
    suspend fun acknowledge(
        api: PhoneDiaryApi,
        id: String,
        action: () -> String?,
    ): CommandApplier.CommandResult {
        val reason = action()
        if (reason == null) {
            safeAckCommand(api, id, "applied", null)
            return CommandApplier.CommandResult(applied = true)
        }
        safeAckCommand(api, id, "rejected", reason)
        return CommandApplier.CommandResult(error = reason)
    }

    fun emergencyStop(
        context: Context,
        commandId: String,
        signatureVerified: Boolean,
        command: JsonObject,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        signatureRefusal(signatureVerified)?.let { return it }
        // The stop's Rekor bundle, when the server sends one, is verified against the stop
        // subject before the gate closes; a tampered bundle is dropped rather than honored.
        val result =
            DeviceOwnerRemoteActions.applyEmergencyStop(
                context = context,
                commandId = commandId,
                rekorProof = proofOf(command),
                nowMs = nowMs,
            )
        result.refusal?.let { return it }
        val store = CollectionGateStore(context)
        val before = store.state(nowMs)
        // The window is the one the remote action just persisted: the stop blocks the wipe for
        // 72 hours, and the collection gate's record carries the same expiry so the two halves
        // of one stop cannot disagree about when it ends.
        val after =
            store.stop(
                CollectionGate.StopReceipt(
                    commandId = commandId,
                    stoppedAt = nowMs,
                    reason = "parent_emergency_stop",
                ),
                windowMs = EmergencyStopCollection.DEFAULT_WINDOW_MS,
            )
        if (!before.stopped) {
            record(
                context,
                "EMERGENCY_STOP_COLLECTION",
                "Collection stopped by a signed parent command",
                mapOf(
                    "command_id" to commandId,
                    "stopped_at" to EmergencyStopCollection.iso(nowMs),
                    "expires_at" to EmergencyStopCollection.iso(nowMs + EmergencyStopCollection.DEFAULT_WINDOW_MS),
                ),
            )
        }
        return if (after.stopped) null else "collection_gate_not_stopped"
    }

    fun resumeCollection(
        context: Context,
        commandId: String,
        issuedAtIso: String?,
        signatureVerified: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        signatureRefusal(signatureVerified)?.let { return it }
        val store = CollectionGateStore(context)
        val before = store.state(nowMs)
        val issuedAt =
            issuedAtIso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: nowMs
        val after = store.resume(CollectionGate.ResumeReceipt(commandId, issuedAt))
        if (before.stopped && !after.stopped) {
            record(
                context,
                "COLLECTION_RESUMED",
                "Collection reopened by a signed parent command",
                mapOf("command_id" to commandId),
            )
        }
        // A resume older than the stop leaves the gate closed. Reporting that as applied would
        // tell a parent their phone is recording again when it is not.
        val stillStopped = store.decision(nowMs) !is CollectionGate.Verdict.Open
        return if (stillStopped) "resume_precedes_stop" else null
    }

    fun remoteLock(
        context: Context,
        commandId: String,
        signatureVerified: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        signatureRefusal(signatureVerified)?.let { return it }
        val result = DeviceOwnerRemoteActions.executeForceLock(context, commandId, true, nowMs)
        return result.error
    }

    fun remoteWipe(
        context: Context,
        commandId: String,
        command: JsonObject,
        signatureVerified: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        signatureRefusal(signatureVerified)?.let { return it }
        val deviceId =
            DeviceStore(context).load()?.deviceId ?: return "device_not_paired"
        val rawExpires = command["expires_at"]?.jsonPrimitive?.contentOrNull
        val expiresAt =
            rawExpires?.let { runCatching { Instant.parse(it).toEpochMilli() / 1000L }.getOrNull() }
                ?: return "missing_expires_at"
        val proof = proofOf(command) ?: return "missing_rekor_proof"
        val result =
            DeviceOwnerRemoteActions.scheduleRemoteWipe(
                context = context,
                deviceId = deviceId,
                commandId = commandId,
                expiresAtSeconds = expiresAt,
                dualSignatureVerified = true,
                rekorProof = proof,
                nowMs = nowMs,
            )
        return result.error
    }

    /**
     * Reads the log entry out of the command payload.
     *
     * The proof travels with the command rather than being fetched, because a phone that has to
     * ask the server for the proof of the server's own request is back to trusting the server.
     */
    @Suppress("ReturnCount") // one named refusal per field: a partial proof must not verify
    internal fun proofOf(command: JsonObject): RekorVerifier.Proof? {
        val rekor = command["payload"]?.jsonObject?.get("rekor") as? JsonObject ?: return null
        val encodedSet = rekor.string("set") ?: return null
        val set = runCatching { Base64.getDecoder().decode(encodedSet) }.getOrNull() ?: return null
        val hashes = (rekor["hashes"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
        return RekorVerifier.Proof(
            logIdHex = rekor.string("log_id") ?: return null,
            logIndex = rekor["log_index"]?.jsonPrimitive?.longOrNull ?: return null,
            treeSize = rekor["tree_size"]?.jsonPrimitive?.longOrNull ?: return null,
            integratedTime = rekor["integrated_time"]?.jsonPrimitive?.longOrNull ?: return null,
            bodyBase64 = rekor.string("body") ?: return null,
            setPayload = set,
            setSignatureBase64 = rekor.string("signature") ?: return null,
            inclusionHashesHex = hashes ?: return null,
            rootHashHex = rekor.string("root") ?: return null,
        )
    }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun record(
        context: Context,
        eventType: String,
        label: String,
        payload: Map<String, String>,
    ) {
        runCatching { CaptureLog.forContext(context).record(eventType, label) }
        runCatching {
            val now = Instant.now().toString()
            EventStore(context).append(
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = eventType,
                    observedAt = now,
                    recordedAt = now,
                    payload =
                        kotlinx.serialization.json.buildJsonObject {
                            payload.forEach { (key, value) -> put(key, value) }
                        },
                ),
            )
        }
    }
}
