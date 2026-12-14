package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** One sensitive read the family did through the portal, as the audit row already stores it. */
data class ProofRead(
    val category: String,
    val rows: Long,
    val createdAt: String,
)

/** A prepared destructive action waiting for a second parent's key. */
data class ProofPending(
    val action: String,
    val expiresAt: String,
)

/**
 * What the child's own phone can prove about itself (W12-02G): the hardware key it enrolled
 * with, the build it is running against the version its family pinned, who has opened its
 * sensitive records, whether a co-sign or a deletion is waiting, and the public log entry if
 * one exists.
 *
 * Parsed rather than drawn straight from JSON so the card renders from one typed shape and
 * the export writes the same facts a test can read.
 */
data class ProofSummary(
    val keyFingerprint: String,
    val attestationLevel: String,
    val appVersion: String,
    val apkSha256: String,
    val pinnedApkSha256: List<String>,
    val reads: List<ProofRead>,
    val pending: ProofPending?,
    val deletionState: String,
    val deletionExecuteAfter: String,
    val rekorLogIndex: String?,
) {
    /** null when there is nothing to compare; true only when the running digest matches. */
    val apkParity: Boolean?
        get() = ApkDigest.matchesPinned(apkSha256, pinnedApkSha256)

    /** The file the child saves; the same facts the card shows, in one JSON document. */
    fun toJson(
        enrollment: Enrollment,
        exportedAt: String,
    ): JsonObject =
        buildJsonObject {
            put("v", 1)
            put("kind", "phone-diary-device-proof")
            put("exported_at", exportedAt)
            put(
                "device",
                buildJsonObject {
                    put("id", enrollment.deviceId)
                    put("name", enrollment.deviceName)
                    put("family_id", enrollment.familyId)
                    put("key_fingerprint", keyFingerprint)
                    put("attestation_level", attestationLevel)
                    put("app_version", appVersion)
                    put("running_apk_sha256", apkSha256)
                },
            )
            put(
                "pinned_apk_sha256",
                buildJsonArray { pinnedApkSha256.forEach { add(JsonPrimitive(it)) } },
            )
            put(
                "apk_parity",
                when (apkParity) {
                    true -> "match"
                    false -> "mismatch"
                    null -> "unverified"
                },
            )
            put(
                "sensitive_reads",
                buildJsonArray {
                    reads.forEach { read ->
                        add(
                            buildJsonObject {
                                put("category", read.category)
                                put("rows", read.rows)
                                put("created_at", read.createdAt)
                            },
                        )
                    }
                },
            )
            pending?.let { waiting ->
                put(
                    "pending_cosign",
                    buildJsonObject {
                        put("action", waiting.action)
                        put("expires_at", waiting.expiresAt)
                    },
                )
            }
            put(
                "family_deletion",
                buildJsonObject {
                    put("state", deletionState)
                    put("execute_after", deletionExecuteAfter)
                },
            )
            rekorLogIndex?.let { put("rekor_log_index", it) }
        }

    companion object {
        const val RPC = "rpc_device_proof_summary_v1"
        private val FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

        /** Parses the RPC answer; a missing device block is "nothing to show", not a crash. */
        fun parse(raw: JsonObject): ProofSummary? {
            val device = raw["device"] as? JsonObject ?: return null
            val pending = raw["pending_cosign"] as? JsonObject
            val deletion = raw["deletion"] as? JsonObject
            return ProofSummary(
                keyFingerprint = device.string("key_fingerprint"),
                attestationLevel = device.string("attestation_level").ifBlank { "unknown" },
                appVersion = device.string("app_version"),
                apkSha256 = device.string("apk_sha256"),
                pinnedApkSha256 =
                    (raw["pinned_apk_sha256"] as? JsonArray)
                        .orEmpty()
                        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        .filter { it.isNotBlank() },
                reads =
                    (raw["sensitive_reads"] as? JsonArray)
                        .orEmpty()
                        .mapNotNull { item ->
                            val row = item as? JsonObject ?: return@mapNotNull null
                            ProofRead(
                                category = row.string("category").ifBlank { "records" },
                                rows = (row["rows"] as? JsonPrimitive)?.longOrNull ?: 0L,
                                createdAt = row.string("created_at"),
                            )
                        },
                pending =
                    pending?.let {
                        ProofPending(
                            action = it.string("action"),
                            expiresAt = it.string("expires_at"),
                        )
                    },
                deletionState = deletion?.string("state")?.ifBlank { "active" } ?: "active",
                deletionExecuteAfter = deletion?.string("execute_after").orEmpty(),
                rekorLogIndex = (raw["rekor_log_index"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            )
        }

        /** A file name that sorts and cannot collide in a downloads folder. */
        fun fileName(
            deviceName: String,
            now: Instant,
        ): String {
            val slug =
                deviceName
                    .trim()
                    .lowercase()
                    .map { if (it.isLetterOrDigit()) it else '-' }
                    .joinToString("")
                    .replace(Regex("-+"), "-")
                    .trim('-')
                    .take(24)
                    .ifBlank { "phone" }
            return "phone-diary-proof-$slug-${FILE_STAMP.format(now)}.json"
        }
    }
}

private fun JsonObject.string(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
