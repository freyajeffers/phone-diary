package com.jeffers.phonediary.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/**
 * The child's copy of their own diary, in the same shape the parent downloads.
 *
 * A diary kept on someone without giving them a copy is surveillance with a receipt, so
 * this is deliberately the *same* file: same columns, same order, same manifest line,
 * same SHA-256. Two different formats would mean the child and the parent could be
 * shown different things and neither could tell.
 */
@Serializable
data class ExportRow(
    @SerialName("event_id") val eventId: String = "",
    @SerialName("event_type") val eventType: String = "",
    @SerialName("observed_at") val observedAt: String = "",
    @SerialName("recorded_at") val recordedAt: String? = null,
    val status: String = "",
    @SerialName("consent_category") val consentCategory: String? = null,
    @SerialName("package") val packageName: String? = null,
    val label: String? = null,
    val title: String? = null,
    val text: String? = null,
    val latitude: String? = null,
    val longitude: String? = null,
    val precision: String? = null,
)

object DeviceExport {
    /** Byte-for-byte the parent's column order. Changing it breaks comparability. */
    val COLUMNS =
        listOf(
            "event_id",
            "event_type",
            "observed_at",
            "recorded_at",
            "status",
            "consent_category",
            "package",
            "label",
            "title",
            "text",
            "latitude",
            "longitude",
            "precision",
        )

    /**
     * RFC 4180 quoting. A notification body contains commas and newlines far more often
     * than one would like, and an unquoted one silently shifts every later column.
     */
    fun cell(value: String?): String {
        val text = value.orEmpty()
        return if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + text.replace("\"", "\"\"") + "\""
        } else {
            text
        }
    }

    fun body(rows: List<ExportRow>): String {
        val out = StringBuilder()
        out.append(COLUMNS.joinToString(",")).append("\r\n")
        for (row in rows) {
            val values =
                listOf(
                    row.eventId,
                    row.eventType,
                    row.observedAt,
                    row.recordedAt,
                    row.status,
                    row.consentCategory,
                    row.packageName,
                    row.label,
                    row.title,
                    row.text,
                    row.latitude,
                    row.longitude,
                    row.precision,
                )
            out.append(values.joinToString(",") { cell(it) }).append("\r\n")
        }
        return out.toString()
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * The manifest comes first and hashes the line without it, so a reader can strip
     * line one, hash the rest, and know whether the file was altered after it was saved.
     */
    fun build(
        rows: List<ExportRow>,
        deviceId: String,
        from: String,
        to: String,
    ): String {
        val payload = body(rows)
        val manifest =
            "# phone-diary export v1 device=$deviceId from=$from to=$to " +
                "rows=${rows.size} sha256=${sha256Hex(payload)}"
        return "$manifest\r\n$payload"
    }
}
