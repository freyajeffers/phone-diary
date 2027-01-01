package com.jeffers.phonediary.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The export path, end to end at the container level: build the payload from a real
 * enrollment on disk, seal it, and open it again.
 *
 * Two things the container must not carry are visible only here, because both come from the
 * device's own state rather than from a literal in the test: the session tokens (which live in
 * `device.json` and must not be copied into the payload) and `device.json.bak` (the crash
 * recovery copy, which must not travel). A test that only constructed a [BackupPayload] by hand
 * could pass while `buildPayload` or `collectExtras` still leaked them.
 */
@RunWith(RobolectricTestRunner::class)
class BackupExportPayloadTest {
    private val key = ByteArray(32) { it.toByte() }

    @Test
    fun `a new export carries no session token and no enrollment backup copy`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val noBackup = context.noBackupFilesDir

        // An enrollment record without session fields is the current portable shape. Session
        // credentials are intentionally not exportable and legacy plaintext records are rejected
        // when the Keystore is unavailable.
        File(noBackup, "device.json").writeText(
            """
            {"deviceId":"device-1","familyId":"family-1","keyFingerprint":"fp","publicKeyPem":"pem"}
            """.trimIndent(),
        )
        // The crash-recovery copy from a previous household, and one ordinary extra file that
        // should still travel.
        File(noBackup, "device.json.bak").writeText(
            """{"deviceId":"old-device","familyId":"old-family","accessToken":"stale-token"}""",
        )
        File(noBackup, "push-endpoint.json").writeText("""{"endpoint":"https://push.example.test/"}""")

        val out = ByteArrayOutputStream()
        BackupService(context).exportTo(out, key)

        val plain = BackupCrypto.openWithKey(out.toByteArray(), key)
        val payload = Json.decodeFromString(BackupPayload.serializer(), plain.decodeToString())

        assertEquals(3, payload.schema)
        assertNotNull("the export still names the device", payload.device)
        assertNull("the new backup carries no access token", payload.device?.accessToken)
        assertNull("the new backup carries no refresh token", payload.device?.refreshToken)

        val encoded = Json.encodeToString(BackupPayload.serializer(), payload)
        assertFalse("a live access token came back", encoded.contains("live-access-token"))
        assertFalse("a live refresh token came back", encoded.contains("live-refresh-token"))
        assertFalse("a stale enrollment came back", encoded.contains("stale-token"))

        assertFalse("device.json must not travel as an extra", payload.extras.containsKey("device.json"))
        assertFalse("device.json.bak must not travel as an extra", payload.extras.containsKey("device.json.bak"))
        assertTrue(
            "an ordinary extra still travels",
            payload.extras.containsKey("push-endpoint.json"),
        )
    }

    @Test
    fun `an exported container restores its preferences and extras without reinstating the enrollment`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val noBackup = context.noBackupFilesDir

        val prefs = context.getSharedPreferences("export_test", Context.MODE_PRIVATE)
        prefs
            .edit()
            .putString("k", "from-backup")
            .putString("backup-only", "from-backup-only")
            .commit()
        File(noBackup, "device.json").writeText(
            """
            {"deviceId":"device-1","familyId":"family-1","keyFingerprint":"fp","publicKeyPem":"pem"}
            """.trimIndent(),
        )
        File(noBackup, "device.json.bak").writeText("""{"deviceId":"old-device","accessToken":"stale-token"}""")
        File(noBackup, "push-endpoint.json").writeText("""{"endpoint":"https://push.example.test/exported"}""")

        val out = ByteArrayOutputStream()
        BackupService(context).exportTo(out, key)
        val sealed = out.toByteArray()
        val payload =
            Json.decodeFromString(
                BackupPayload.serializer(),
                BackupCrypto.openWithKey(sealed, key).decodeToString(),
            )

        // Now the phone a restore would run on: no enrollment, and the old extra gone so the
        // restore's own write is visible.
        File(noBackup, "device.json").delete()
        File(noBackup, "device.json.bak").delete()
        File(noBackup, "push-endpoint.json").writeText("""{"endpoint":"https://push.example.test/existing"}""")
        prefs
            .edit()
            .putString("k", "in-memory")
            .putString("existing-only", "keep-me")
            .commit()

        val device = checkNotNull(payload.device) { "the export names a device" }
        val verified =
            BackupService(context).verify(
                sealed,
                RestoreGate.Authorization(
                    deviceId = device.deviceId,
                    familyId = device.familyId,
                    backupKey = key,
                    backupVerified = true,
                ),
            )
        val result = BackupService(context).apply(verified, clearExisting = false)

        assertFalse("a restore does not reinstate the enrollment", result.deviceRestored)
        assertEquals("the extra file is restored", 1, result.extras)
        assertEquals(
            "keepExisting preserves an existing preference value",
            "in-memory",
            context.getSharedPreferences("export_test", Context.MODE_PRIVATE).getString("k", ""),
        )
        assertEquals(
            "keepExisting preserves a preference absent from the backup",
            "keep-me",
            context.getSharedPreferences("export_test", Context.MODE_PRIVATE).getString("existing-only", ""),
        )
        assertEquals(
            "keepExisting still imports a new preference",
            "from-backup-only",
            context.getSharedPreferences("export_test", Context.MODE_PRIVATE).getString("backup-only", ""),
        )
        assertTrue("the existing extra file remains", File(noBackup, "push-endpoint.json").exists())
        assertEquals(
            "keepExisting does not overwrite an existing extra",
            "{\"endpoint\":\"https://push.example.test/existing\"}",
            File(noBackup, "push-endpoint.json").readText(),
        )
        assertFalse("no enrollment was reinstated", File(noBackup, "device.json").exists())
        assertFalse("no stale enrollment copy was reinstated", File(noBackup, "device.json.bak").exists())
    }
}
