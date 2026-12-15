package com.jeffers.phonediary.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The upload envelope (§16). One envelope per sync cycle; the server accepts
 * each collection atomically, so a rejected event does not discard usage.
 *
 * Field names are snake_case on purpose: they are the wire contract with
 * `rpc_sync_v1`, and `SyncEnvelopeTest` pins every key so a rename cannot pass
 * the build while breaking the server.
 */
@Serializable
data class DeviceEvent(
    @SerialName("event_id") val eventId: String,
    @SerialName("event_type") val eventType: String,
    @SerialName("schema_version") val schemaVersion: Int = SyncLimits.CURRENT_SCHEMA_VERSION,
    @SerialName("observed_at") val observedAt: String,
    @SerialName("recorded_at") val recordedAt: String? = null,
    val timezone: String? = null,
    val status: String = "observed",
    val source: String = "device",
    @SerialName("consent_category") val consentCategory: String? = null,
    @SerialName("consent_version") val consentVersion: Int? = null,
    @SerialName("policy_revision") val policyRevision: Int? = null,
    val payload: JsonObject = JsonObject(emptyMap()),
    /**
     * This phone's own monotonic sequence number (R6-01).
     *
     * Allocated from one counter that only ever goes up, so a gap is evidence rather than an
     * inference: the server stores it beside `entry_hash`, and the offline verifier can prove
     * that a batch covered `local_seq` 41,004–41,506 without asking the phone. The queue's own
     * row id cannot serve — it is reused once the table is emptied, so the same number would
     * describe two different events.
     *
     * Null only for an event a build older than this one queued; a current build stamps every
     * event it stores, and every event it sends without storing.
     *
     * Last in the class on purpose: it was added to a type with positional call sites, and a
     * field in the middle would silently re-bind the arguments after it.
     */
    @SerialName("local_seq") val localSeq: Long? = null,
)

@Serializable
data class UsageBucket(
    @SerialName("local_date") val localDate: String,
    val timezone: String? = null,
    @SerialName("package_name") val packageName: String,
    val category: String? = null,
    @SerialName("foreground_seconds") val foregroundSeconds: Int,
    val source: String = "usage_stats",
    val completeness: String = "partial",
)

@Serializable
data class Heartbeat(
    @SerialName("app_version") val appVersion: String,
    @SerialName("os_version") val osVersion: String? = null,
    // R7-04: only a heartbeat travelling with a signed device proof may move the server's
    // `devices.timezone`; the unsigned device-info bag no longer carries this field.
    @SerialName("timezone") val timezone: String? = null,
)

@Serializable
data class CommandAck(
    @SerialName("command_id") val commandId: String,
    val state: String,
    @SerialName("rejection_code") val rejectionCode: String? = null,
)

@Serializable
data class PolicyAck(
    val revision: Int,
    val state: String,
)

@Serializable
data class DeviceProof(
    @SerialName("device_key_fingerprint") val deviceKeyFingerprint: String,
    @SerialName("batch_sha256") val batchSha256: String,
    @SerialName("proof_signature") val proofSignature: String,
    val algorithm: String = "ECDSA-P256",
)

@Serializable
data class SyncEnvelope(
    @SerialName("cycle_id") val cycleId: String,
    val events: List<DeviceEvent> = emptyList(),
    val usage: List<UsageBucket> = emptyList(),
    val heartbeat: Heartbeat? = null,
    @SerialName("command_acks") val commandAcks: List<CommandAck> = emptyList(),
    @SerialName("policy_ack") val policyAck: PolicyAck? = null,
    val proof: DeviceProof? = null,
)

/** Server-side caps (§16.4). Exceeding one is a `PT413`, so the client checks first. */
object SyncLimits {
    const val MAX_EVENTS = 500
    const val MAX_USAGE_BUCKETS = 200
    const val MAX_COMMAND_ACKS = 50
    const val MAX_ENVELOPE_BYTES = 1_048_576
    const val CURRENT_SCHEMA_VERSION = 1
}

data class EnvelopeProblem(
    val field: String,
    val message: String,
)

val SyncJson: Json =
    Json {
        encodeDefaults = false
        explicitNulls = false
        ignoreUnknownKeys = true
    }

/**
 * Client-side pre-flight. The server still validates; this exists so an
 * oversized envelope is caught before it costs a round trip, and so the reason
 * is local and specific.
 */
fun SyncEnvelope.validate(): List<EnvelopeProblem> {
    val problems = mutableListOf<EnvelopeProblem>()
    if (events.size > SyncLimits.MAX_EVENTS) {
        problems += EnvelopeProblem("events", "${events.size} events exceeds ${SyncLimits.MAX_EVENTS}")
    }
    if (usage.size > SyncLimits.MAX_USAGE_BUCKETS) {
        problems += EnvelopeProblem("usage", "${usage.size} buckets exceeds ${SyncLimits.MAX_USAGE_BUCKETS}")
    }
    // R6-01. Nulls are what a build older than this one queued, so they are not a fault; a
    // batch whose numbers go backwards is, because the phone allocated them one at a time in
    // the order it recorded things and a reordering can only come from a bug or a rewrite.
    events.forEachIndexed { index, event ->
        val seq = event.localSeq ?: return@forEachIndexed
        val previous = events.take(index).lastOrNull { it.localSeq != null }?.localSeq ?: return@forEachIndexed
        if (seq <= previous) {
            problems += EnvelopeProblem("events[$index].local_seq", "$seq follows $previous")
        }
    }
    if (commandAcks.size > SyncLimits.MAX_COMMAND_ACKS) {
        problems += EnvelopeProblem("command_acks", "${commandAcks.size} acks exceeds ${SyncLimits.MAX_COMMAND_ACKS}")
    }
    val bytes = SyncJson.encodeToString(SyncEnvelope.serializer(), this).toByteArray().size
    if (bytes > SyncLimits.MAX_ENVELOPE_BYTES) {
        problems += EnvelopeProblem("envelope", "$bytes bytes exceeds ${SyncLimits.MAX_ENVELOPE_BYTES}")
    }
    return problems
}

/** Splits a backlog into envelopes the server will accept. */
fun List<DeviceEvent>.chunkedForUpload(size: Int = SyncLimits.MAX_EVENTS): List<List<DeviceEvent>> =
    if (isEmpty()) emptyList() else chunked(size)
