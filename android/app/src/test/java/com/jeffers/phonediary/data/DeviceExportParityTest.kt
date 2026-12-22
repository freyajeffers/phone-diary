package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The phone's copy and the parent's download are the same document, so they are held to
 * one set of vectors rather than to each other's opinions: `export-parity-vectors.json`
 * in `src/test/resources` is read here and by `portal/test/export-parity.test.mjs`, and a
 * change to either exporter that the other did not make fails one of those two tests.
 *
 * The Android side owns one thing the vectors cannot express — the byte-order mark and
 * the manifest are *bytes in a file*, and the reader's rule is "strip line one, hash the
 * rest" — so that is asserted here directly.
 */
class DeviceExportParityTest {
    private val vectors = loadVectors()

    /** The header row, from the vectors rather than from COLUMNS: it is what is being checked. */
    private val header: String get() = vectors.strings("columns").joinToString(",")

    @Test
    fun `the header is the column order the portal writes`() {
        assertEquals(vectors.strings("columns"), DeviceExport.COLUMNS)
        assertEquals(header + EOL, DeviceExport.body(emptyList()))
    }

    @Test
    fun `the mark is the three bytes Excel reads`() {
        val bytes = DeviceExport.CSV_BOM.toByteArray(Charsets.UTF_8)
        assertArrayEquals(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), bytes)
        assertEquals(vectors.string("bom"), DeviceExport.CSV_BOM)
    }

    @Test
    fun `a cell is neutralised the same way on both sides`() {
        for (case in vectors.objects("neutralised")) {
            val value = case.string("value")
            assertEquals("neutralised $value", case.string("expected"), DeviceExport.neutralise(value))
        }
    }

    @Test
    fun `a cell is quoted the same way on both sides`() {
        for (case in vectors.objects("cells")) {
            val value = case.string("value")
            assertEquals("quoted $value", case.string("expected"), DeviceExport.cell(value))
        }
    }

    @Test
    fun `a record is the same line on both sides`() {
        for (record in vectors.objects("records")) {
            val line = DeviceExport.body(listOf(record.row())).removePrefix(header + EOL)
            assertEquals(record.string("name"), record.string("csv_line") + EOL, line)
        }
    }

    @Test
    fun `the body is the portal's csv, line for line`() {
        val records = vectors.objects("records")
        val expected = (listOf(header) + records.map { it.string("csv_line") }).joinToString(EOL) + EOL
        assertEquals(expected, DeviceExport.body(records.map { it.row() }))
    }

    @Test
    fun `the file starts with the mark and keeps the manifest on its first line`() {
        val rows = vectors.objects("records").map { it.row() }
        val text = DeviceExport.build(rows, "device-1", "from", "to")
        assertTrue(text.startsWith(DeviceExport.CSV_BOM))
        // The bytes, not just the character: EF BB BF at offset 0 of the file, which is
        // what Excel sniffs. The bare body carries no mark, so a reader who strips the
        // first line has no stray mark left in the middle of the csv.
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertArrayEquals(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()),
            bytes.copyOfRange(0, 3),
        )
        assertTrue(!DeviceExport.body(rows).startsWith(DeviceExport.CSV_BOM))
        // A reader strips the first line and hashes the rest; the mark rides on that
        // line, so the hash still covers exactly the bytes left in the reader's hands.
        val file = text.removePrefix(DeviceExport.CSV_BOM)
        val manifest = file.substringBefore(EOL)
        val body = file.substringAfter(EOL)
        assertEquals(DeviceExport.body(rows), body)
        assertTrue(manifest.contains("rows=${rows.size}"))
        assertEquals(DeviceExport.sha256Hex(body), manifest.substringAfter("sha256="))
    }

    @Test
    fun `the name is the same name the portal writes`() {
        for (case in vectors.objects("file_names")) {
            val nickname = case.stringOrNull("nickname")
            val name = DeviceExport.fileName(nickname, case.string("format"), Instant.parse(case.string("at")))
            assertEquals("nickname ${nickname ?: "null"}", case.string("expected"), name)
        }
    }

    @Test
    fun `a name carries no path, quote or control character`() {
        val allowed = Regex("^phone-diary-[A-Za-z0-9][A-Za-z0-9_-]*-\\d{4}-\\d{2}-\\d{2}T\\d{6}\\.(csv|json)$")
        for (case in vectors.objects("file_names")) {
            assertTrue(case.string("expected"), allowed.matches(case.string("expected")))
        }
    }

    @Test
    fun `a format the route cannot pass still cannot carry a path`() {
        // The extension is normalised, not trusted: a format of "../../etc/passwd" is a
        // format string the route should never hand over, and it still may not smuggle
        // a separator into the name. Same case as the portal's test of the same name.
        val at = Instant.parse(vectors.objects("file_names").first().string("at"))
        val name = DeviceExport.fileName("Maddie", "../../etc/passwd", at)
        assertEquals(false, name.contains('/') || name.contains('\\'))
        assertEquals("phone-diary-Maddie-2026-12-06T092211.etcpasswd", name)
    }

    private companion object {
        const val EOL = "\r\n"

        fun loadVectors(): JsonObject {
            val stream = DeviceExportParityTest::class.java.getResourceAsStream("/export-parity-vectors.json")
            requireNotNull(stream) { "export-parity-vectors.json is missing from src/test/resources" }
            return stream.use { Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject }
        }
    }
}

private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content

private fun JsonObject.stringOrNull(key: String): String? {
    val value = get(key)
    return if (value is JsonPrimitive && value !is JsonNull) value.content else null
}

private fun JsonObject.objects(key: String): List<JsonObject> = (getValue(key) as JsonArray).map { it.jsonObject }

private fun JsonObject.strings(key: String): List<String> {
    val values = getValue(key) as JsonArray
    return values.map { it.jsonPrimitive.content }
}

/** The thirteen column values the vectors carry, in the order both files write them. */
private fun JsonObject.row(): ExportRow {
    val values = getValue("values").jsonObject
    return ExportRow(
        eventId = values.string("event_id"),
        eventType = values.string("event_type"),
        observedAt = values.string("observed_at"),
        recordedAt = values.string("recorded_at"),
        status = values.string("status"),
        consentCategory = values.string("consent_category"),
        packageName = values.string("package"),
        label = values.string("label"),
        title = values.string("title"),
        text = values.string("text"),
        latitude = values.string("latitude"),
        longitude = values.string("longitude"),
        precision = values.string("precision"),
    )
}
