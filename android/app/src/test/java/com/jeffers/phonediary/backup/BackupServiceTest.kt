package com.jeffers.phonediary.backup

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.mainSource
import kotlinx.serialization.json.Json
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

    @Test
    fun `a preference symlink is refused rather than followed`() {
        val root = temp.newFolder("shared_prefs_symlink")
        val outside = temp.newFolder("outside_prefs")
        val real = File(outside, "capture.xml").apply { writeText("<map />") }
        Files.createSymbolicLink(File(root, "capture.xml").toPath(), real.toPath())
        assertNull(BackupConfinement.prefsName(root, "capture"))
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
                "device.json.bak",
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
        assertTrue(
            "the crash-recovery enrollment copy must not travel either",
            BackupService.excludedFromBackup.contains("device.json.bak"),
        )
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

    // --- R3-01: no key material in a server-openable container ---------------------------

    @Test
    fun `a new backup's device block carries the public half and neither session token`() {
        // The container is sealed with a key Supabase holds, so anything inside it is readable
        // by the server that can release that key plus the file. A live session token in there
        // would be a credential the family can keep, so the new device block carries the public
        // half only.
        val stored =
            Enrollment(
                deviceId = "device-1",
                familyId = "family-1",
                keyFingerprint = "aa:bb",
                publicKeyPem = "-----BEGIN PUBLIC KEY-----\nAAA\n-----END PUBLIC KEY-----",
                accessToken = "live-access-token",
                refreshToken = "live-refresh-token",
            )
        val payload =
            BackupPayload(
                packageName = "com.jeffers.phonediary",
                versionName = "1.0",
                createdAt = "2026-12-11T00:00:00Z",
                device = backupDevice(stored),
            )
        val encoded = Json.encodeToString(BackupPayload.serializer(), payload)

        assertNull("the access token is not part of a new device block", payload.device?.accessToken)
        assertNull("the refresh token is not part of a new device block", payload.device?.refreshToken)
        assertFalse("a live access token came back", encoded.contains("live-access-token"))
        assertFalse("a live refresh token came back", encoded.contains("live-refresh-token"))
        assertFalse("a private key field came back", encoded.contains("privateKey", ignoreCase = true))
        assertFalse("a PKCS#8 blob came back", encoded.contains("pkcs8", ignoreCase = true))
        assertTrue("the public fingerprint is what the portal shows", encoded.contains("keyFingerprint"))
        assertTrue("the public key is still carried", encoded.contains("BEGIN PUBLIC KEY"))
    }

    @Test
    fun `a schema 2 backup with old tokens still decodes and a new export does not copy them`() {
        // Old backups must keep restoring: the token fields survive the decode, and the only
        // thing that has changed is what a new backup writes.
        val old =
            """
            {"schema":2,"packageName":"com.jeffers.phonediary","versionName":"1.0",
             "createdAt":"2026-12-01T00:00:00Z",
             "device":{"deviceId":"d","familyId":"f","keyFingerprint":"fp","publicKeyPem":"pem",
                       "accessToken":"old-access","refreshToken":"old-refresh"}}
            """.trimIndent()

        val payload = Json.decodeFromString(BackupPayload.serializer(), old)
        assertEquals(2, payload.schema)
        assertEquals("old-access", payload.device?.accessToken)
        assertEquals("old-refresh", payload.device?.refreshToken)

        val fresh =
            backupDevice(
                Enrollment(
                    deviceId = "d",
                    familyId = "f",
                    keyFingerprint = "fp",
                    publicKeyPem = "pem",
                    accessToken = "old-access",
                    refreshToken = "old-refresh",
                ),
            )
        assertNull("a new backup must not carry the old token", fresh.accessToken)
        assertNull("a new backup must not carry the old refresh token", fresh.refreshToken)
    }

    @Test
    fun `the backup layout version is bumped so an old build refuses a newer file`() {
        // 3 dropped the session tokens. A schema-2 file still imports; a newer build is the
        // only thing that should refuse a schema-3 file.
        assertEquals(3, BackupPayload.SCHEMA)
    }

    @Test
    fun `the export walker applies the same exclusion list`() {
        // The exclusion set is only half the fix: the collector has to ask it per file, or
        // device.json.bak could be added to the set and still travel.
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/backup/BackupService.kt"))
        val collect =
            source
                .substringAfter("private fun collectExtras()")
                .substringBefore("private fun isExcludedFromBackup")
        assertTrue(
            "collectExtras must only export reviewed portable paths",
            collect.contains("isPortableExtra(path)"),
        )
        assertTrue(
            "and the same predicate must answer the confinement question",
            source.contains("private fun isExcludedFromBackup(name: String): Boolean = name in excludedFromBackup"),
        )
    }

    @Test
    fun `the export never names the identity key`() {
        // A guard rather than a proof: `buildPayload` needs a Context, so the contract it must
        // keep — no unwrapping, no key field — is stated against the source that would break it.
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/backup/BackupService.kt"))

        assertFalse(source.contains("wrappedPrivateKey"))
        assertFalse(source.contains("privateKeyPkcs8Base64"))
        // The vault is reached in exactly one place, and that place destroys it: the wipe. A
        // second mention would be a read, which is how the private key got into the container
        // in the first place (R3-01).
        val vaultUses = Regex("""DeviceKeyVault\s*\.\s*(\w+)""").findAll(source).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("destroy"), vaultUses)
    }

    @Test
    fun `the reset sweep covers every private directory and destroys the wrapping key`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/backup/BackupService.kt"))
        val wipe =
            source
                .substringAfter("private fun clearLocalState()")
                .substringBefore("private fun buildPayload()")
        assertTrue(wipe.contains("context.noBackupFilesDir"))
        assertTrue(wipe.contains("context.cacheDir"))
        assertTrue(wipe.contains("context.codeCacheDir"))
        assertTrue(wipe.contains("check(DeviceKeyVault.destroy())"))
        assertTrue(wipe.contains("DiaryDatabase.wipe(context)"))
    }

    @Test
    fun `custody state is refused as a file and as a value`() {
        setOf("split_custody_latched", "pinned_parent_keys", "boot_counter", "last_sync_seq").forEach { name ->
            assertTrue("$name must not travel as an extra", excluded(name))
        }
    }

    @Test
    fun `an export is refused while a family has latched custody`() {
        assertEquals(ExportGate.CUSTODY_LATCHED, ExportGate.refusal(latched = true, authorized = false))
        assertNull("an unlatched family may still migrate its own phone", ExportGate.refusal(latched = false, authorized = false))
        assertNull(ExportGate.refusal(latched = true, authorized = true))
    }

    @Test
    fun `the refusal says what to do rather than only that it failed`() {
        assertTrue(ExportGate.SENTENCE.contains("parent"))
        assertTrue(ExportGate.SENTENCE.contains("portal"))
    }
}
