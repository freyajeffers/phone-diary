package com.jeffers.phonediary.backup

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * R12-A2-01: what a restore is allowed to touch.
 *
 * The file that arrives is encrypted to this device's backup key and its hash is checked
 * against the server's record, so *provenance* is already decided by the time `apply()` runs.
 * What is left is the payload's own content: preference names and `noBackupFilesDir` paths,
 * arriving as text, written by the one operation in the app that deletes local state first.
 *
 * A payload that is legitimately this device's can still name `../../databases/diary.db`, a
 * `device.json` that carries someone else's identity, or a `LegacyMigration` JSON file the
 * next start would import. Each of those is refused here, and refused entries are counted so
 * the person restoring reads a number instead of a clean success over half a payload.
 */
class BackupServiceTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val prefDir: File by lazy { temp.newFolder("shared_prefs") }

    private fun excluded(name: String): Boolean = name in BackupService.excludedFromBackup

    // --- Preference files ---------------------------------------------------------------

    @Test
    fun `a preference file this install already has is restored`() {
        File(prefDir, "usage_ledger.xml").writeText("<map />")
        assertEquals("usage_ledger", BackupConfinement.prefsName(prefDir, "usage_ledger"))
    }

    @Test
    fun `a preference file this build never created is refused`() {
        // The allowlist is the phone's own state: `clearLocalState()` clears these files
        // rather than deleting them, so the set survives the wipe that precedes the write.
        assertNull(BackupConfinement.prefsName(prefDir, "somebody_elses_store"))
    }

    @Test
    fun `a preference name is a name, never a path`() {
        File(prefDir, "capture.xml").writeText("<map />")
        val escapes =
            listOf(
                "../databases/diary",
                "sub/capture",
                "/data/data/com.jeffers.phonediary/shared_prefs/capture",
                "..",
                ".",
                "",
                " capture",
                "capture\n",
                "x".repeat(65),
            )
        for (name in escapes) {
            assertNull("\"$name\" was accepted as a preference name", BackupConfinement.prefsName(prefDir, name))
        }
    }

    // --- Extras under noBackupFilesDir ---------------------------------------------------

    @Test
    fun `an extra lands inside noBackupFilesDir`() {
        val root = temp.newFolder("no_backup")
        val target = BackupConfinement.extraTarget(root, "push-endpoint.json", ::excluded)
        assertEquals(File(root, "push-endpoint.json"), target)
        // A nested name is allowed because the export walks the tree depth-first; what
        // matters is where it resolves to.
        temp.newFolder("no_backup", "cursors")
        assertNotNull(BackupConfinement.extraTarget(root, "cursors/one.json", ::excluded))
    }

    @Test
    fun `a traversal out of noBackupFilesDir is refused`() {
        val root = temp.newFolder("no_backup")
        val escapes =
            listOf(
                "../shared_prefs/capture.xml",
                "sub/../../databases/diary.db",
                "..",
                "../",
                "/etc/hosts",
                "a//b",
                "a/./b",
                "push-endpoint.json\n",
                "x".repeat(201),
                "sub\\escape",
            )
        for (name in escapes) {
            assertNull("\"$name\" escaped noBackupFilesDir", BackupConfinement.extraTarget(root, name, ::excluded))
        }
    }

    @Test
    fun `the files that must not travel cannot be injected either`() {
        val root = temp.newFolder("no_backup")
        val forbidden =
            listOf(
                "device.json",
                "pd_db_key.bin",
                "events.json",
                "policy.json",
                "captures.json",
                // A nested spelling of the same exclusion is the interesting one: the name
                // is checked, not the path, so a payload cannot smuggle it into a folder.
                "cursors/device.json",
            )
        for (name in forbidden) {
            val target = BackupConfinement.extraTarget(root, name, ::excluded)
            assertNull("\"$name\" is excluded from export, so it is excluded from import", target)
        }
        assertTrue("the exclusion list is the real one", BackupService.excludedFromBackup.contains("device.json"))
    }

    @Test
    fun `a symlink is refused rather than followed`() {
        val root = temp.newFolder("no_backup")
        val outside = temp.newFolder("outside")
        // A directory symlink inside the root: the *parent* resolves outside it.
        Files.createSymbolicLink(File(root, "cursors").toPath(), outside.toPath())
        assertNull(
            "a directory symlink is a write somewhere else",
            BackupConfinement.extraTarget(root, "cursors/push-endpoint.json", ::excluded),
        )

        // A file symlink at the target itself.
        val real = File(outside, "real.json").apply { writeText("{}") }
        Files.createSymbolicLink(File(root, "push-endpoint.json").toPath(), real.toPath())
        assertNull(
            "a file symlink is a write somewhere else",
            BackupConfinement.extraTarget(root, "push-endpoint.json", ::excluded),
        )
    }

    // --- The call sites ------------------------------------------------------------------

    @Test
    fun `apply routes every entry through the confinement`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/backup/BackupService.kt"))
        val apply = source.substringAfter("fun apply(").substringBefore("fun wipeLocalState(")
        assertTrue("preference names are checked", apply.contains("BackupConfinement.prefsName("))
        assertTrue("extra paths are checked", apply.contains("BackupConfinement.extraTarget("))
        // The old shape — a path straight from the payload — is the bug, not a style choice.
        assertFalse("an unchecked extra target came back", apply.contains("File(context.noBackupFilesDir, name)"))
        // Refusals are counted and returned, not swallowed.
        assertTrue(apply.contains("refusedPrefs"))
        assertTrue(apply.contains("refusedExtras"))
    }

    @Test
    fun `a refused entry is reported in the result`() {
        val refused = BackupService.Result(deviceRestored = true, prefFiles = 3, prefEntries = 9, extras = 1, refused = 2)
        assertEquals(2, refused.refused)
        // The default keeps an existing constructor call honest: nothing refused reads as 0
        // rather than as "unknown".
        assertEquals(0, BackupService.Result(true, 0, 0, 0).refused)
    }
}
