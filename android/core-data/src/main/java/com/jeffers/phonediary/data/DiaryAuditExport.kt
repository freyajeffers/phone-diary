package com.jeffers.phonediary.data

import com.jeffers.phonediary.data.DiaryAudit.Integrity
import com.jeffers.phonediary.data.DiaryAudit.Report
import com.jeffers.phonediary.data.DiaryAudit.RowReport
import com.jeffers.phonediary.data.DiaryAudit.Signature
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The audit as a file the child can keep or hand to someone.
 *
 * Two forms, both from the same [Report] and both byte-stable for the same database: no
 * wall-clock time of its own (the report's own `generatedAt` is the only stamp, and it comes
 * from the audit), no map iteration order that is not explicitly sorted, and no hash that
 * depends on the host. A person comparing an export they saved yesterday with one they save
 * today can diff them, and a verifier outside the family can re-run the checks from the JSON
 * alone because every row carries the bytes each hash covers.
 *
 * The text form is for a reader: a line per row, in plain language, with the hashes short
 * enough to compare by eye. The JSON form is for a machine: every field the audit computed,
 * full hashes, and the payload of each row verbatim.
 */
object DiaryAuditExport {
    /** The version of the document shape below; a reader refuses one it does not know. */
    const val VERSION: Int = 1

    const val KIND: String = "phone-diary-diary-audit"

    private val STAMP: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

    /** Indented so a person can read a saved file, and still one fixed order. */
    private val pretty: Json = Json { prettyPrint = true }

    /** The export's file name, in the same shape the other exports use. */
    fun fileName(
        deviceName: String?,
        format: String,
        at: Instant,
    ): String = DeviceExport.fileName(deviceName, format, at).replace("phone-diary-", "phone-diary-audit-")

    /**
     * The JSON document.
     *
     * Every list is in the order the audit produced it (tables in a fixed order, rows by
     * primary key, payload keys sorted), and every value is a string or a number the audit
     * already computed -- so two runs over one database are the same bytes.
     */
    fun json(
        report: Report,
        deviceId: String,
    ): String {
        val document =
            buildJsonObject {
                put("v", VERSION)
                put("kind", KIND)
                put("generated_at", STAMP.format(Instant.ofEpochMilli(report.generatedAt)))
                put("device_id", deviceId)
                put("summary", report.summary())
                put("summary_other", report.otherSummary())
                put("all_intact", report.allIntact)
                put("counts", counts(report))
                put("pinned_key_ids", array(report.pinnedKeyIds))
                put("device_key_fingerprint", report.deviceKeyFingerprint)
                put(
                    "chain",
                    buildJsonObject {
                        put("first", report.chainFirst)
                        put("last", report.chainLast)
                        put("breaks", array(report.chainBreaks.map { it.toString() }))
                        put("gaps", report.chainGaps)
                        put("unlinked", report.chainUnlinked)
                    },
                )
                put("rows", buildJsonArray { report.rows.forEach { add(row(it)) } })
            }
        return pretty.encodeToString(JsonObject.serializer(), document)
    }

    /**
     * The human-readable document: a summary, then one block per row.
     *
     * The hash lines are the part that makes it handable to someone else: each one names what
     * it covers, so a reader with the database can reproduce it rather than trust it.
     */
    fun text(
        report: Report,
        deviceId: String,
    ): String =
        buildString {
            appendLine("Phone Diary -- audit of the rows on this phone")
            appendLine("Generated ${STAMP.format(Instant.ofEpochMilli(report.generatedAt))} on device $deviceId")
            appendLine()
            appendLine(report.summary())
            appendLine(report.otherSummary())
            appendLine()
            appendLine("Tables")
            report.tableCounts.forEach { (table, count) -> appendLine("  $table: $count rows") }
            appendLine("Keys")
            appendLine("  policy keys pinned by this app: ${report.pinnedKeyIds.joinToString(", ").ifEmpty { "none" }}")
            appendLine("  this phone's key: ${report.deviceKeyFingerprint.ifEmpty { "not readable" }}")
            appendLine("Chain")
            appendLine("  first #${report.chainFirst ?: "-"}, last #${report.chainLast ?: "-"}")

            appendLine("  gaps ${report.chainGaps}")
            if (report.chainUnlinked > 0) {
                appendLine("  rows with no link recorded (written before the chain existed): ${report.chainUnlinked}")
            }
            appendLine("  one link covers: ${com.jeffers.phonediary.db.ChainLink.COVERS}")
            if (report.chainBreaks.isNotEmpty()) {
                appendLine("  broken at: ${report.chainBreaks.joinToString(", ") { "#$it" }}")
            }
            appendLine()
            appendLine("Rows")
            report.rows.forEach { row ->
                appendLine()
                appendRow(row)
            }
        }

    private fun StringBuilder.appendRow(row: RowReport) {
        appendLine(
            "[${row.integrity.glyph}] ${row.table} ${row.rowId} -- ${row.kind} -- " +
                "${row.integrity.word}, signature ${row.signature.word}",
        )
        appendLine("    ${row.sentence}")
        row.problems.forEach { problem -> appendLine("    ! $problem") }
        appendLine("    bytes: ${row.sizeBytes}")
        appendLine("    hash: ${row.computedHash}")
        appendLine("      covers ${row.hashCovers}")
        if (row.storedHash != null) appendLine("      stored ${row.storedHash}")
        if (row.link != null) {
            appendLine("    link: ${row.link}")
            appendLine("      previous ${row.previousLink ?: "(start)"}")
            appendLine("      expected ${row.expectedLink ?: "(not checkable)"}")
        }
        if (row.keyId.isNotEmpty()) appendLine("    key: ${row.keyId}")
        row.columns.forEach { (name, value) -> appendLine("    $name: $value") }
        if (row.payload.isNotEmpty()) {
            appendLine("    payload:")
            row.payload.forEach { (key, value) ->
                val unknown = if (key in row.unknownKeys) " (not a key this app writes)" else ""
                appendLine("      $key: $value$unknown")
            }
        }
    }

    private fun counts(report: Report): JsonObject =
        buildJsonObject {
            put("rows", report.total)
            put("broken", report.broken)
            put("unchecked", report.unchecked)
            put("signatures_verified", report.signed)
            put("signatures_not_verified", report.notVerified)
        }

    private fun row(row: RowReport): JsonObject =
        buildJsonObject {
            put("table", row.table)
            put("row_id", row.rowId)
            put("kind", row.kind)
            put("at", row.at)
            put("size_bytes", row.sizeBytes)
            put("integrity", row.integrity.name.lowercase())
            put("signature", row.signature.name.lowercase())
            put("key_id", row.keyId)
            put("sentence", row.sentence)
            put("problems", array(row.problems))
            put("stored_hash", row.storedHash)
            put("computed_hash", row.computedHash)
            put("hash_covers", row.hashCovers)
            put("link", row.link)
            put("previous_link", row.previousLink)
            put("expected_link", row.expectedLink)
            put("columns", pairs(row.columns))
            put("payload", pairs(row.payload))
            put("unknown_payload_keys", array(row.unknownKeys))
        }

    private fun pairs(values: List<Pair<String, String>>): JsonObject =
        buildJsonObject { values.forEach { (name, value) -> put(name, value) } }

    private fun array(values: List<String>): JsonArray = buildJsonArray { values.forEach { add(JsonPrimitive(it)) } }

    /** The word a person reads for a row's signature, in the export as on the screen. */
    fun signatureWord(signature: Signature): String = signature.word

    /** The word a person reads for a row's integrity, in the export as on the screen. */
    fun integrityWord(integrity: Integrity): String = integrity.word
}
