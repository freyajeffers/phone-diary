package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The child's file must be the parent's file: same columns, same order, and a manifest
 * whose hash still matches after a reader strips it.
 */
class DeviceExportTest {
    private fun row(text: String) =
        ExportRow(
            eventId = "e1111111-1111-1111-1111-111111111111",
            eventType = "NOTIFICATION_POSTED",
            observedAt = "2026-11-23T04:02:00Z",
            recordedAt = "2026-11-23T04:02:01Z",
            status = "observed",
            consentCategory = "notification_text",
            packageName = "com.example.chat",
            label = "Chat",
            title = "Mum",
            text = text,
        )

    @Test
    fun `the header is the parent's column order`() {
        val body = DeviceExport.body(emptyList())
        assertEquals(DeviceExport.COLUMNS.joinToString(","), body.substringBefore("\r\n"))
    }

    @Test
    fun `a comma in a notification is quoted`() {
        val line = DeviceExport.body(listOf(row("home by six, or seven"))).lines()[1]
        assertTrue(line.contains("\"home by six, or seven\""))
    }

    @Test
    fun `quotes are doubled, not escaped with a backslash`() {
        val line = DeviceExport.body(listOf(row("she said \"no\""))).lines()[1]
        assertTrue(line.contains("\"she said \"\"no\"\"\""))
    }

    @Test
    fun `a newline stays inside its cell`() {
        val line = DeviceExport.body(listOf(row("first line\nsecond line"))).lines()
        // lines() splits on \n, so a quoted newline legitimately produces three pieces;
        // the record itself must still be readable as one quoted cell.
        assertTrue(line.size >= 3)
        assertTrue(line[1].contains("\"first line"))
    }

    @Test
    fun `a formula in a notification is neutralised, not executed`() {
        // The child's own copy is opened in the same spreadsheet the parent's is, so the
        // portal's formula rule has to hold here too.
        assertEquals("'=1+1", DeviceExport.neutralise("=1+1"))
        assertTrue(DeviceExport.body(listOf(row("=HYPERLINK(\"http://evil\")"))).contains("'=HYPERLINK"))
    }

    @Test
    fun `the manifest hashes the body it precedes`() {
        val rows = listOf(row("home by six"))
        val text = DeviceExport.build(rows, "device-1", "from", "to")
        // The byte-order mark belongs to the first line, so a reader who strips that line
        // is left with exactly the bytes the manifest hashed.
        val file = text.removePrefix(DeviceExport.CSV_BOM)
        val manifest = file.substringBefore("\r\n")
        val body = file.substringAfter("\r\n")
        assertTrue(manifest.startsWith("# phone-diary export v1 device=device-1"))
        assertTrue(manifest.contains("rows=1"))
        assertEquals(DeviceExport.sha256Hex(body), manifest.substringAfter("sha256="))
    }

    @Test
    fun `editing the body invalidates the manifest`() {
        val text = DeviceExport.build(listOf(row("home by six")), "d", "f", "t")
        val tampered = text.replace("home by six", "home by nine")
        val file = tampered.removePrefix(DeviceExport.CSV_BOM)
        val manifest = file.substringBefore("\r\n")
        val body = file.substringAfter("\r\n")
        assertTrue(!manifest.contains("sha256=${DeviceExport.sha256Hex(body)}"))
    }
}
