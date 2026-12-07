package com.jeffers.phonediary.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The child's copy of their own diary, in the same shape the parent downloads.
 *
 * A diary kept on someone without giving them a copy is surveillance with a receipt, so
 * this is deliberately the *same* file: same columns, same order, same manifest,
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
    /**
     * Three bytes at the head of the file that say "this is UTF-8".
     *
     * Excel reads a CSV in the machine's legacy encoding unless it is told otherwise, so a
     * phone called "Zoë" arrives as "ZoÃ«" in the one place a parent opens the diary in a
     * spreadsheet. The portal writes the same mark at the head of its CSV (`CSV_BOM` in
     * `portal/src/lib/export.js`).
     */
    const val CSV_BOM = "\uFEFF"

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

    /** Long enough to read at a glance, short enough that a filesystem will not truncate it. */
    private const val MAX_SLUG = 40

    private val MARKS = Regex("\\p{M}+")
    private val DISALLOWED = Regex("[^A-Za-z0-9_-]+")
    private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HHmmss").withZone(ZoneOffset.UTC)

    /**
     * Spreadsheet formulas are executable content, and the child's own copy is opened in
     * the same spreadsheet. A cell whose first non-space character is =, +, -, @, a tab or
     * a carriage return is prefixed with an apostrophe before the RFC 4180 quoting step.
     * Leading spaces are skipped (Excel does too), but a leading tab or CR is itself a
     * trigger, so only spaces are skipped — the same rule as `sanitizeCell` in the portal.
     */
    fun neutralise(value: String?): String {
        val text = value.orEmpty()
        val first = text.trimStart(' ').firstOrNull()
        return if (first != null && "=+-@\t\r".contains(first)) "'$text" else text
    }

    /**
     * RFC 4180 quoting. A notification body contains commas and newlines far more often
     * than one would like, and an unquoted one silently shifts every later column.
     */
    fun cell(value: String?): String {
        val text = neutralise(value)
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
     * The byte-order mark rides on that first line, so stripping the line strips it too
     * and the hash still covers exactly what the reader has left.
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
        return "$CSV_BOM$manifest\r\n$payload"
    }

    /**
     * A filename that cannot smuggle a path or a shell metacharacter.
     *
     * The portal's rules, in Kotlin (`exportFileName` in `portal/src/lib/export.js`): the
     * nickname is folded to plain ASCII ("Zoë" is "Zoe", not "Zo"), every run of anything
     * else becomes one dash, and the dashes at either end are removed, so "../../etc/passwd"
     * names the file "etc-passwd" and a name that is only punctuation falls back to
     * "device". The stamp is UTC to the second, so the same instant names the same file on
     * both sides; the vectors in `src/test/resources/export-parity-vectors.json` keep the
     * two implementations together.
     */
    fun fileName(
        nickname: String?,
        format: String,
        at: Instant,
    ): String {
        val extension = format.lowercase().filter { it.isLetterOrDigit() }.ifEmpty { "txt" }
        return "phone-diary-${slug(nickname)}-${STAMP.format(at)}.$extension"
    }

    private fun slug(nickname: String?): String {
        val folded = Normalizer.normalize(nickname.orEmpty(), Normalizer.Form.NFD).replace(MARKS, "")
        val trimmed = DISALLOWED.replace(folded, "-").trim('-')
        val dashed = trimmed.take(MAX_SLUG).trimEnd('-')
        return dashed.ifEmpty { "device" }
    }
}
