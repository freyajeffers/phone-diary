package com.jeffers.phonediary.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put

/** A pending, device-scoped Release 0.3 capture ask. */
@Serializable
data class MediaRequestRow(
    val id: String,
    val kind: String,
    val state: String,
    val nonce: String,
    @SerialName("requested_at") val requestedAt: String,
    @SerialName("expires_at") val expiresAt: String,
)

/** Release 0.3 device-side RPCs kept outside PhoneDiaryApi's transport budget. */
fun PhoneDiaryApi.pendingMediaRequests(): List<MediaRequestRow> {
    val raw =
        request(
            "GET",
            "/rest/v1/media_requests?state=eq.pending&order=expires_at.asc",
            body = null,
            token = requireSessionToken(),
        )
    return kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonArray.map {
        kotlinx.serialization.json.Json
            .decodeFromJsonElement(MediaRequestRow.serializer(), it)
    }
}

fun PhoneDiaryApi.respondMediaRequest(
    requestId: String,
    state: String,
) = rpc(
    "rpc_respond_media_request_v1",
    buildJsonObject {
        put("p_request", requestId)
        put("p_state", state)
    },
)

fun PhoneDiaryApi.recordMediaArtifact(
    requestId: String,
    durationSeconds: Double,
    byteSize: Long,
    sha256: String,
) = rpc(
    "rpc_record_media_artifact_v1",
    buildJsonObject {
        put("p_request", requestId)
        put("p_duration_seconds", durationSeconds)
        put("p_byte_size", byteSize)
        put("p_sha256", sha256)
    },
)
