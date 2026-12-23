package com.jeffers.phonediary.db

import com.jeffers.phonediary.data.CaptureRecord
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.StoredPolicy
import com.jeffers.phonediary.data.SyncJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Between the wire types and the rows.
 *
 * The event payload is stored encoded, so these are the only places that know how a
 * `DeviceEvent` becomes a row and back. Keeping the queue's encoding identical to the
 * upload's is deliberate: a serialization fault fails an upload, which is visible, rather
 * than quietly producing a row that is missing a field.
 */
internal val DeviceEvent.encoded: String
    get() = SyncJson.encodeToString(DeviceEvent.serializer(), this)

/** The platform's notification key, when the event carries one. */
internal fun DeviceEvent.notificationKey(): String? = payload.text("notification_key")

/** The sender's own digest of the content, used to skip an unchanged re-post. */
internal fun DeviceEvent.contentHash(): String? = payload.text("content_hash")

internal fun DeviceEvent.toRow(): EventRow =
    EventRow(
        eventId = eventId,
        eventType = eventType,
        notificationKey = notificationKey(),
        contentHash = contentHash(),
        payload = encoded,
    )

internal fun EventRow.toEvent(): DeviceEvent = SyncJson.decodeFromString(DeviceEvent.serializer(), payload)

internal fun StoredPolicy.toRow(): PolicyRow {
    val row =
        PolicyRow(
            revision = revision,
            keyId = keyId,
            signingKeyPem = signingKeyPem,
            canonical = canonical,
            body = body,
            appliedAt = appliedAtEpochMillis,
            signedPayload = signedPayloadBase64,
            signature = signatureBase64,
            envelopeVersion = envelopeVersion,
        )
    return row
}

internal fun PolicyRow.toStoredPolicy(): StoredPolicy {
    val policy =
        StoredPolicy(
            revision = revision,
            keyId = keyId,
            signingKeyPem = signingKeyPem,
            canonical = canonical,
            body = body,
            appliedAtEpochMillis = appliedAt,
            signedPayloadBase64 = signedPayload,
            signatureBase64 = signature,
            envelopeVersion = envelopeVersion,
        )
    return policy
}

internal fun CaptureRecord.toRow(): CaptureRow = CaptureRow(recordedAt = at, type = type, label = label)

internal fun CaptureRow.toRecord(): CaptureRecord = CaptureRecord(at = recordedAt, type = type, label = label)

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
