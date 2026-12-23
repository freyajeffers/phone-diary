package com.jeffers.phonediary.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.charset.StandardCharsets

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
    /**
     * How many packages the usage cap left out of this envelope (R9-AN-07).
     *
     * `usage` is capped at [SyncLimits.MAX_USAGE_BUCKETS], and a cap with no signal is
     * a day that reads as complete when it is not. Zero is the default and is not sent
     * (`encodeDefaults = false`). It rides beside `usage` rather than inside a bucket
     * because a bucket is a measured span: a synthetic "truncated" row would be a
     * package that was never in front, and `rpc_ingest_usage_v1` reads only the array.
     */
    @SerialName("usage_truncated_package_count") val usageTruncatedPackageCount: Int = 0,
    val heartbeat: Heartbeat? = null,
    @SerialName("command_acks") val commandAcks: List<CommandAck> = emptyList(),
    @SerialName("policy_ack") val policyAck: PolicyAck? = null,
    val proof: DeviceProof? = null,
)

/** Server-side caps (§16.4). Exceeding one is a `PT413`, so the client checks first. */
object SyncLimits {
    const val MAX_EVENTS = 500
    const val SAFE_EVENTS_BYTES = 900_000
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

/**
 * Takes the largest ordered prefix that fits the event payload budget.
 *
 * The byte count mirrors the hardware batch proof's input: an encoded JSON array of
 * [DeviceEvent] values using [SyncJson], including the array brackets and commas.
 * An oversized first event is retained so the caller can isolate it as a poison
 * pill rather than repeatedly making no progress.
 */
fun List<DeviceEvent>.takeWithinByteBudget(
    maxBytes: Int = SyncLimits.SAFE_EVENTS_BYTES,
    maxCount: Int = SyncLimits.MAX_EVENTS,
): List<DeviceEvent> {
    if (isEmpty() || maxCount <= 0) return emptyList()

    val selected = ArrayList<DeviceEvent>(minOf(size, maxCount))
    var encodedBytes = 2 // '[' and ']'
    for (event in this) {
        if (selected.size >= maxCount) break

        // DeviceEvent.serializer() is the element representation used by the
        // ListSerializer in HardwareBatchProof; count its UTF-8 bytes directly.
        val eventBytes =
            SyncJson
                .encodeToString(DeviceEvent.serializer(), event)
                .toByteArray(StandardCharsets.UTF_8)
                .size
        val separatorBytes = if (selected.isEmpty()) 0 else 1
        val nextBytes = encodedBytes + separatorBytes + eventBytes

        // Always retain the first event, even when it cannot fit by itself, so
        // PoisonPillRecovery receives it and can quarantine the offending row.
        if (selected.isNotEmpty() && nextBytes > maxBytes) break

        selected += event
        encodedBytes = nextBytes

        // No later event can fit after an oversized first event; stopping here
        // also guarantees the returned list remains a single poison-pill item.
        if (selected.size == 1 && nextBytes > maxBytes) break
    }
    return selected
}
