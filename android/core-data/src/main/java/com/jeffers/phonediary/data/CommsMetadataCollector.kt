package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The server's non-error outcomes; none is retried or queued by the client. */
object SnapshotReportStatus {
    const val STORED = "stored"
    const val THROTTLED = "throttled"
    const val SHED = "shed"
}

/** Pure validation and throttling decisions for metadata-only communications rows. */
object CommsMetadataCollector {
    private val peerHash = Regex("[0-9a-f]{64}")
    private val directions = setOf("incoming", "outgoing", "missed", "unknown")

    sealed interface Decision {
        data class Accepted(
            val row: JsonObject,
        ) : Decision

        data class Rejected(
            val reason: String,
        ) : Decision
    }

    fun permissionState(granted: Boolean): String = if (granted) "granted" else "denied"

    fun decide(
        peerHash: String,
        direction: String,
        occurredAt: String,
        durationSeconds: Int,
        packageName: String? = null,
    ): Decision {
        if (!this.peerHash.matches(peerHash)) return Decision.Rejected("invalid_peer_hash")
        if (direction !in directions) return Decision.Rejected("invalid_direction")
        if (occurredAt.isBlank()) return Decision.Rejected("missing_occurred_at")
        if (durationSeconds !in 0..86_400) return Decision.Rejected("invalid_duration")
        return Decision.Accepted(
            buildJsonObject {
                put("peer_hash", peerHash)
                put("direction", direction)
                put("occurred_at", occurredAt)
                put("duration_seconds", durationSeconds)
                if (!packageName.isNullOrBlank()) put("package_name", packageName)
            },
        )
    }
}
