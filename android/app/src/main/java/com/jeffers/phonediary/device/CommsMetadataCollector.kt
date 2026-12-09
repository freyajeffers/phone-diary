package com.jeffers.phonediary.device

import com.jeffers.phonediary.data.PhoneDiaryApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Metadata-only communication producer. It never accepts a raw peer in a wire row. */
object CommsMetadataCollector {
    const val MAX_BATCH = 50
    const val SALT_LABEL = "family-v1"

    enum class Gate { POLICY, CONSENT, PERMISSION }

    data class Row(
        val kind: String,
        val peerHash: String,
        val peerHashKey: String,
        val direction: String,
        val occurredAt: String,
        val durationSeconds: Int?,
        val packageName: String? = null,
        val meta: JsonObject = JsonObject(emptyMap()),
    ) {
        fun toJson(): JsonObject =
            buildJsonObject {
                put("kind", kind)
                put("peer_hash", peerHash)
                put("peer_hash_key", peerHashKey)
                put("direction", direction)
                put("occurred_at", occurredAt)
                durationSeconds?.let { put("duration_seconds", it) }
                packageName?.let { put("package_name", it) }
                put("meta", meta)
            }

        companion object {
            fun call(
                peer: String,
                occurredAt: String,
                durationSeconds: Int?,
                saltLabel: String = SALT_LABEL,
                salt: ByteArray,
                direction: String = "unknown",
            ) = Row(
                kind = "CALL_LIFECYCLE",
                peerHash = peerHash(saltLabel, peer, salt),
                peerHashKey = saltLabel,
                direction = direction,
                occurredAt = occurredAt,
                durationSeconds = durationSeconds,
            )
        }
    }

    sealed interface Outcome {
        data class Accepted(
            val accepted: Int,
            val duplicate: Int,
        ) : Outcome

        data class Refused(
            val gate: Gate,
        ) : Outcome
    }

    fun peerHash(
        saltLabel: String,
        peer: String,
        salt: ByteArray,
    ): String {
        require(saltLabel.matches(Regex("[a-z0-9-]{1,32}")))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val bytes = mac.doFinal((saltLabel + ":" + peer).toByteArray(StandardCharsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun <T> batches(rows: List<T>): List<List<T>> = rows.chunked(MAX_BATCH)

    fun report(
        api: PhoneDiaryApi,
        rows: List<Row>,
        policyOptIn: Boolean,
        consentGranted: Boolean,
        permissionGranted: Boolean,
    ): Outcome {
        if (!policyOptIn) return Outcome.Refused(Gate.POLICY)
        if (!consentGranted) return Outcome.Refused(Gate.CONSENT)
        if (!permissionGranted) return Outcome.Refused(Gate.PERMISSION)
        var accepted = 0
        var duplicate = 0
        batches(rows).forEach { batch ->
            if (batch.isEmpty()) return@forEach
            val result =
                api.rpc(
                    "rpc_report_comms_metadata_v1",
                    buildJsonObject {
                        put("p_rows", kotlinx.serialization.json.JsonArray(batch.map { it.toJson() }))
                        put("p_permission", "granted")
                    },
                )
            accepted += result["accepted"]?.toString()?.toIntOrNull() ?: 0
            duplicate += result["duplicate"]?.toString()?.toIntOrNull() ?: 0
        }
        return Outcome.Accepted(accepted, duplicate)
    }
}
