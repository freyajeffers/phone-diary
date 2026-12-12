package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The archive a graduation hands over.
 *
 * The failure this prevents is quiet: SAF reports a successful write, the parent removes Device
 * Owner, and the folder turns out to hold two of three documents. So the assertions are about
 * catching that before the hand-back — a missing file, a file altered in transit, and the
 * happy path where three documents and their manifest agree.
 */
class GraduationArchiveTest {
    private val policy = """{"revisions":[{"revision":1}]}"""
    private val consents = """{"receipts":[{"category":"usage"}]}"""
    private val report = """{"device_id":"d1","trust_level":"graduated"}"""

    private fun written() =
        mapOf(
            GraduationArchive.POLICY_HISTORY to policy,
            GraduationArchive.CONSENT_RECEIPTS to consents,
            GraduationArchive.UNENROLL_REPORT to report,
        )

    @Test
    fun `the archive is the three documents the plan promises`() {
        assertEquals(
            listOf("policy_history.json", "consent_receipts.json", "unenroll_report.json"),
            GraduationArchive.DOCUMENTS,
        )
        assertEquals(
            GraduationArchive.DOCUMENTS,
            GraduationArchive.documents(policy, consents, report).map { it.name },
        )
    }

    @Test
    fun `a manifest is sorted sha256sum lines that end with a newline`() {
        val manifest = GraduationArchive.manifest(GraduationArchive.documents(policy, consents, report))
        val lines = manifest.trimEnd('\n').split("\n")
        assertEquals(3, lines.size)
        // Sorted by file name, the order `sha256sum --sort` would print. Sorting the whole
        // line would sort by digest, which orders nothing a reader can find.
        val names = lines.map { it.substringAfter("  ") }
        assertEquals(names.sorted(), names)
        assertTrue(manifest.endsWith("\n"))
        for (line in lines) {
            assertTrue(line, GraduationArchive.manifestLineIsWellFormed(line))
        }
    }

    @Test
    fun `the manifest does not depend on the order the documents arrive in`() {
        val documents = GraduationArchive.documents(policy, consents, report)
        val forwards = GraduationArchive.manifest(documents)
        val backwards = GraduationArchive.manifest(documents.reversed())
        assertEquals(forwards, backwards)
    }

    @Test
    fun `three identical documents read back are the happy path`() {
        assertEquals(
            GraduationArchive.Verdict.Ok,
            GraduationArchive.verify(GraduationArchive.documents(policy, consents, report), written()),
        )
    }

    @Test
    fun `a missing document stops the hand-back by name`() {
        val missing = written().toMutableMap().apply { remove(GraduationArchive.CONSENT_RECEIPTS) }
        assertEquals(
            GraduationArchive.Verdict.Missing(GraduationArchive.CONSENT_RECEIPTS),
            GraduationArchive.verify(GraduationArchive.documents(policy, consents, report), missing),
        )
    }

    @Test
    fun `a document altered after writing is corrupt, not accepted`() {
        val altered =
            written().toMutableMap().apply {
                put(GraduationArchive.POLICY_HISTORY, """{"revisions":[]}""")
            }
        assertEquals(
            GraduationArchive.Verdict.Corrupt(GraduationArchive.POLICY_HISTORY),
            GraduationArchive.verify(GraduationArchive.documents(policy, consents, report), altered),
        )
    }

    @Test
    fun `a manifest line that could not have been written is refused`() {
        assertTrue(GraduationArchive.manifestLineIsWellFormed("${"a".repeat(64)}  policy_history.json"))
        assertEquals(false, GraduationArchive.manifestLineIsWellFormed("not-a-digest  policy_history.json"))
        assertEquals(false, GraduationArchive.manifestLineIsWellFormed("${"a".repeat(64)} policy_history.json"))
        assertEquals(false, GraduationArchive.manifestLineIsWellFormed("${"a".repeat(64)}  "))
        assertEquals(false, GraduationArchive.manifestLineIsWellFormed(""))
    }

    @Test
    fun `the digest is the one sha256sum would print`() {
        // The empty string's SHA-256, the one value every implementation agrees on.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            GraduationArchive.sha256(""),
        )
        assertNotEquals(GraduationArchive.sha256("a"), GraduationArchive.sha256("A"))
    }
}
