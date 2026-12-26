package com.jeffers.phonediary.data

import com.jeffers.phonediary.db.ChainLink
import com.jeffers.phonediary.db.DeadLetterRow
import com.jeffers.phonediary.db.EventRow
import com.jeffers.phonediary.db.MetaRow
import com.jeffers.phonediary.security.Sha256
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The audit export, as a file someone else can check.
 *
 * Two properties matter and both are asserted here rather than assumed:
 *
 *  - **Byte-stability.** The same database exported twice is the same bytes. That is what
 *    makes a saved copy worth comparing with a later one, and it is easy to lose -- a map
 *    iterated without sorting, a clock read at export time, a locale-dependent number.
 *  - **Completeness.** Every row the audit reported is in the file with both hashes and what
 *    they cover, every payload key is there, and the unknown ones are marked. An export that
 *    quietly drops a field is worse than no export, because it looks like the whole story.
 */
class DiaryAuditExportTest {
    private val generatedAt = Instant.parse("2026-12-20T10:00:00Z").toEpochMilli()

    private fun report(): DiaryAudit.Report {
        val first =
            EventRow(
                seq = 1,
                eventId = "e1",
                eventType = "NOTIFICATION_POSTED",
                notificationKey = "key",
                contentHash = "collector",
                payload = """{"package":"com.example.chat","zeta":"last","alpha":{"nested":true}}""",
            ).let { row -> row.copy(payloadSha256 = Sha256.hex(row.payload)) }
        val linked = first.copy(chainHash = ChainLink.next(null, first))
        val second =
            EventRow(
                seq = 2,
                eventId = "e2",
                eventType = "SCREEN_TEXT",
                notificationKey = null,
                contentHash = null,
                payload = """{"package_name":"com.example.browser"}""",
            ).let { row -> row.copy(payloadSha256 = "00".repeat(32)) }
        return DiaryAudit.audit(
            DiaryAudit.Snapshot(events = listOf(linked, second), meta = listOf(MetaRow("event_local_seq", "7"))),
            now = generatedAt,
        )
    }

    @Test
    fun `the same database exports the same bytes`() {
        val first = report()
        val second = report()

        assertEquals(DiaryAuditExport.json(first, "device-1"), DiaryAuditExport.json(second, "device-1"))
        assertEquals(DiaryAuditExport.text(first, "device-1"), DiaryAuditExport.text(second, "device-1"))
    }

    @Test
    fun `the export is stable across a rebuild of the same rows in another order of keys`() {
        // The payload's keys are stored as written; the export sorts them, so the same
        // events encoded with a different key order produce the same document.
        val one = report()
        val row = one.rows.first { it.table == "events" }
        assertEquals(listOf("alpha", "package", "zeta"), row.payload.map { it.first })
    }

    @Test
    fun `every row is in the JSON with both hashes and what they cover`() {
        val report = report()
        val document = Json.parseToJsonElement(DiaryAuditExport.json(report, "device-1")).jsonObject

        assertEquals("1", document["v"]?.jsonPrimitive?.content)
        assertEquals(DiaryAuditExport.KIND, document["kind"]?.jsonPrimitive?.content)
        val rows = document["rows"]!!.jsonArray.map { it.jsonObject }
        assertEquals("one entry per audited row", report.total, rows.size)
        rows.forEach { row ->
            assertTrue("a stored or computed hash is named", row.containsKey("computed_hash"))
            assertTrue("what the hash covers is named", row["hash_covers"]?.jsonPrimitive?.content?.isNotBlank() == true)
            assertTrue("the payload is in the file", row.containsKey("payload"))
            assertTrue("the columns are in the file", row.containsKey("columns"))
        }
    }

    @Test
    fun `every payload key is in the export and an unknown one is marked`() {
        val report = report()
        val document = Json.parseToJsonElement(DiaryAuditExport.json(report, "device-1")).jsonObject
        val events = document["rows"]!!.jsonArray.map { it.jsonObject }.filter { row -> row["table"]?.jsonPrimitive?.content == "events" }
        val first = events.first()

        assertEquals(
            listOf("alpha", "package", "zeta"),
            first["payload"]!!.jsonObject.keys.sorted(),
        )
        assertEquals(
            "a key this build does not write is named, not dropped",
            listOf("alpha", "zeta"),
            first["unknown_payload_keys"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `the text form is a document a person can read, with the summary first`() {
        val text = DiaryAuditExport.text(report(), "device-1")

        assertTrue(text.startsWith("Phone Diary -- audit of the rows on this phone"))
        assertTrue("the summary is the same sentence the screen shows", text.contains(report().summary()))
        assertTrue("the hash line says what it covers", text.contains("covers the payload text"))
        assertTrue("an unknown key is called out", text.contains("(not a key this app writes)"))
        assertTrue("the chain rule is written down", text.contains(ChainLink.COVERS))
        assertTrue("no table is missing", text.contains("meta: 1 rows"))
    }

    @Test
    fun `the file name is the audit's, not the diary copy's`() {
        val name = DiaryAuditExport.fileName("Zoë's phone", "json", Instant.parse("2026-12-20T10:00:00Z"))

        assertTrue(name, name.startsWith("phone-diary-audit-"))
        assertTrue(name, name.endsWith(".json"))
        assertEquals(
            "the same instant names the same file",
            name,
            DiaryAuditExport.fileName("Zoë's phone", "json", Instant.parse("2026-12-20T10:00:00Z")),
        )
    }

    @Test
    fun `a broken row is broken in the export too`() {
        val document = Json.parseToJsonElement(DiaryAuditExport.json(report(), "device-1")).jsonObject
        val rows = document["rows"]!!.jsonArray.map { it.jsonObject }

        val broken = rows.filter { row -> row["integrity"]?.jsonPrimitive?.content == "broken" }
        assertEquals(listOf("#2"), broken.map { row -> row["row_id"]?.jsonPrimitive?.content })
        assertTrue(
            "and its reason is in the file",
            broken.single()["problems"]!!.jsonArray.isNotEmpty(),
        )
        assertEquals("false", document["all_intact"]?.jsonPrimitive?.content)
    }

    /** A shape check that the document is valid JSON at all, not just assembled. */
    @Test
    fun `the export parses as one JSON object`() {
        val parsed = Json.parseToJsonElement(DiaryAuditExport.json(report(), "device-1"))
        assertTrue(parsed is JsonObject)
    }

    @Test
    fun `a dead-letter DeviceEvent envelope unwraps cleanly with zero unknown keys`() {
        val encoded =
            """{"event_id":"e-dl-1","event_type":"COLLECTION_ACCESS_REVOKED","observed_at":"2026-12-26T03:13:06.502202Z","recorded_at":"2026-12-26T03:13:06.502202Z","payload":{"capability":"usage_access","capture_monotonic":{"elapsed_realtime_ms":42550772,"boot_count":15}},"local_seq":2}"""
        val deadLetter =
            DeadLetterRow(
                seq = 1,
                eventId = "e-dl-1",
                eventType = "COLLECTION_ACCESS_REVOKED",
                observedAt = "2026-12-26T03:13:06.502202Z",
                localSeq = 2,
                quarantinedAt = generatedAt,
                security = 0,
                payload = encoded,
                payloadSha256 = Sha256.hex(encoded),
            )
        val report = DiaryAudit.audit(DiaryAudit.Snapshot(deadLetters = listOf(deadLetter)), now = generatedAt)
        val document = Json.parseToJsonElement(DiaryAuditExport.json(report, "device-1")).jsonObject
        val row = document["rows"]!!.jsonArray.single().jsonObject

        assertEquals(
            "known envelope and inner payload keys produce no false-positive unknowns",
            emptyList<String>(),
            row["unknown_payload_keys"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertTrue(
            "inner payload keys are preserved under payload.*",
            row["payload"]!!.jsonObject.containsKey("payload.capability") &&
                row["payload"]!!.jsonObject.containsKey("payload.capture_monotonic"),
        )
        assertTrue(
            "text form does not flag known envelope keys",
            !DiaryAuditExport.text(report, "device-1").contains("(not a key this app writes)"),
        )
    }

    @Test
    fun `unknown outer and inner keys inside a dead-letter envelope are both flagged`() {
        val encoded =
            """{"event_id":"e-dl-2","event_type":"COLLECTION_ACCESS_REVOKED","observed_at":"2026-12-26T03:13:06Z","recorded_at":"2026-12-26T03:13:06Z","rogue_outer":"x","payload":{"capability":"usage_access","rogue_inner":"y"},"local_seq":3}"""
        val deadLetter =
            DeadLetterRow(
                seq = 2,
                eventId = "e-dl-2",
                eventType = "COLLECTION_ACCESS_REVOKED",
                observedAt = "2026-12-26T03:13:06Z",
                localSeq = 3,
                quarantinedAt = generatedAt,
                security = 0,
                payload = encoded,
                payloadSha256 = Sha256.hex(encoded),
            )
        val report = DiaryAudit.audit(DiaryAudit.Snapshot(deadLetters = listOf(deadLetter)), now = generatedAt)
        val document = Json.parseToJsonElement(DiaryAuditExport.json(report, "device-1")).jsonObject
        val row = document["rows"]!!.jsonArray.single().jsonObject
        val text = DiaryAuditExport.text(report, "device-1")

        assertEquals(
            listOf("payload.rogue_inner", "rogue_outer"),
            row["unknown_payload_keys"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertTrue(text.contains("rogue_outer: x (not a key this app writes)"))
        assertTrue(text.contains("payload.rogue_inner: y (not a key this app writes)"))
    }
}
