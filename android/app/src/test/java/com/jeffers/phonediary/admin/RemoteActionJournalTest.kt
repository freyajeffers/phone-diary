package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The action journal's storage contract (R9-CR-03, R10-ADV8-04).
 *
 * The journal is the part that must survive a reboot, so the tests here treat the file as the
 * device would: a fresh reader over the same file is a "reboot". The fields are asserted
 * individually because acceptance (4) names them — action id, verification result, activation,
 * and the outcome timestamps — and a record that lost one of them would fail quietly otherwise.
 */
class RemoteActionJournalTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var journalFile: File

    @Before
    fun setUp() {
        journalFile = File(folder.root, "remote_action_journal.jsonl")
    }

    private fun journal(): FileRemoteActionJournal = FileRemoteActionJournal(journalFile)

    @Test
    fun `a record round trips every field`() {
        val journal = journal()
        val record =
            RemoteActionRecord(
                actionId = "cmd-wipe-1",
                kind = "remote_wipe",
                commandId = "cmd-wipe-1",
                deviceId = "device-1",
                verification = "verified",
                activatedAtMs = 1_000L,
                expiresAtMs = 90_060_000L,
                outcome = "scheduled",
                outcomeAtMs = 1_000L,
                detail = "24h countdown starts now",
            )

        journal.append(record)

        val read = journal().all().single()
        assertEquals(record.actionId, read.actionId)
        assertEquals(record.kind, read.kind)
        assertEquals(record.commandId, read.commandId)
        assertEquals(record.deviceId, read.deviceId)
        assertEquals(record.verification, read.verification)
        assertEquals(record.activatedAtMs, read.activatedAtMs)
        assertEquals(record.expiresAtMs, read.expiresAtMs)
        assertEquals(record.outcome, read.outcome)
        assertEquals(record.outcomeAtMs, read.outcomeAtMs)
        assertEquals(record.detail, read.detail)
    }

    @Test
    fun `entries survive a new reader over the same file`() {
        val first = journal()
        first.append(
            RemoteActionRecord(
                "cmd-1",
                "remote_stop",
                verification = "signature_only",
                activatedAtMs = 1L,
                outcome = "activated",
                outcomeAtMs = 1L,
                expiresAtMs =
                    72L * 60L * 60L * 1000L + 1L,
            ),
        )

        // A new instance is the reboot: same file, fresh reader.
        val afterReboot = journal()
        assertEquals(1, afterReboot.all().size)
        assertEquals("cmd-1", afterReboot.all().single().actionId)
    }

    @Test
    fun `a torn trailing line is skipped and earlier entries survive`() {
        val journal = FileRemoteActionJournal(journalFile)
        journal.append(
            RemoteActionRecord(
                "cmd-1",
                "remote_wipe",
                verification = "verified",
                activatedAtMs = 1L,
                outcome = "scheduled",
                outcomeAtMs = 1L,
            ),
        )
        journalFile.appendText("{\"actionId\":\"cmd-2\",\"kind\":\"remote_wipe\"") // torn write

        val entries = journal().all()

        assertEquals(1, entries.size)
        assertEquals("cmd-1", entries.single().actionId)
    }

    @Test
    fun `a missing journal reads as empty`() {
        assertTrue(journal().all().isEmpty())
    }

    @Test
    fun `a dropped refusal is journaled with its refusal reason`() {
        val journal = journal()
        journal.append(
            RemoteActionRecord(
                actionId = "cmd-wipe-2",
                kind = "remote_wipe",
                commandId = "cmd-wipe-2",
                verification = "rejected:rekor_inclusion_proof_invalid",
                activatedAtMs = 5L,
                outcome = "dropped",
                outcomeAtMs = 5L,
                detail = "invalid_or_missing_rekor_proof",
            ),
        )

        val entry = journal().all().single()
        assertEquals("dropped", entry.outcome)
        assertEquals("rejected:rekor_inclusion_proof_invalid", entry.verification)
        assertNull(entry.expiresAtMs)
        assertEquals("invalid_or_missing_rekor_proof", entry.detail)
        assertTrue(entry.actionId == "cmd-wipe-2")
    }
}
