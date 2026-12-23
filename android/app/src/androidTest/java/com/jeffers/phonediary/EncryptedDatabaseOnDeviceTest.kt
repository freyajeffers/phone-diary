package com.jeffers.phonediary

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import com.jeffers.phonediary.security.DatabaseKeyState
import com.jeffers.phonediary.security.DatabaseKeyVault
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.SecureRandom

/**
 * The encryption itself, on a phone.
 *
 * The JVM gate runs the whole storage stack over framework SQLite, because SQLCipher's
 * engine is a native Android binary. That leaves exactly one claim unproven off-device:
 * that the bytes on disk are ciphertext — in the database file *and* in the write-ahead log
 * beside it, which is where a committed row lives until a checkpoint (R12-A2-08). This test
 * opens a real SQLCipher database with a random key, writes through the same facade the app
 * uses, and looks at every file the engine created; then it proves the key is load-bearing
 * by opening the same file with a different one, and that the key vault refuses to mint a
 * replacement when the wrapped key is missing or corrupt.
 *
 * It uses its own database name, and it saves and restores any real key file it has to move
 * aside, so it never reads or clobbers the phone's own diary or pairing.
 */
@RunWith(AndroidJUnit4::class)
class EncryptedDatabaseOnDeviceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val name = "instrumented-encryption.db"
    private val marker = "PRIVATE-DIARY-MARKER-5f2c1e"

    @After
    fun cleanUp() {
        listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
            File("${context.getDatabasePath(name).path}$suffix").delete()
        }
        // The key is per database: a wrapped key left behind without its file
        // makes the next database in this process fail closed ("database exists
        // but pd_db_key.bin does not"), which is the rule, not a test failure.
        DatabaseKeyVault.delete(context)
    }

    @Test
    fun `the database and its WAL are ciphertext and the key is what opens them`() {
        val key = randomKey()
        val database = DiaryDatabase.openWithKey(context, name, key)

        // The pragmas are part of the security claim: deleted rows are overwritten rather
        // than left in freed pages, and SQLCipher zeroes its own heap copies of keys and
        // pages. Both are set in the factory's postKey hook, so this reads them back from
        // the live connection (R12-A2-08).
        assertEquals("cipher_memory_security must be ON", 1L, pragmaLong(database, "cipher_memory_security"))
        assertEquals("secure_delete must be ON", 1L, pragmaLong(database, "secure_delete"))
        assertEquals("temporary pages must stay in memory", 2L, pragmaLong(database, "temp_store"))

        EventStore(database).append(
            DeviceEvent(
                eventId = "e1",
                eventType = "SCREEN_TEXT",
                observedAt = "2026-11-30T00:00:00Z",
                payload = JsonObject(mapOf("text" to JsonPrimitive(marker))),
            ),
        )
        assertEquals(1, EventStore(database).size())

        val engine =
            database.openHelper.readableDatabase
                .query("PRAGMA cipher_version")
                .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        assertTrue("SQLCipher must be the engine, not framework SQLite: $engine", !engine.isNullOrBlank())
        assertEquals(
            "the write-ahead log must be the journal mode",
            "wal",
            textPragma(database, "journal_mode"),
        )

        val file = context.getDatabasePath(name)
        val wal = File("${file.path}-wal")
        assertTrue("the write-ahead log must exist while the database is open", wal.exists())
        // While the database is still open — before any checkpoint folds the WAL — neither
        // the database nor its log may contain the text that was written. The WAL used to
        // be the file this test never looked at.
        for (candidate in listOf(file, wal)) {
            assertFalse(
                "${candidate.name} must not carry plaintext diary text",
                containsMarker(candidate),
            )
        }
        assertNotEquals(
            "a SQLCipher database must not start with the plaintext SQLite header",
            "SQLite format 3\u0000",
            String(file.readBytes().copyOfRange(0, 16), Charsets.ISO_8859_1),
        )

        database.close()

        // The key is load-bearing: the same bytes with a different key must not open.
        val wrongKey = runCatching { DiaryDatabase.openWithKey(context, name, randomKey()) }
        assertTrue("a wrong key must not open the database", wrongKey.isFailure)
        runCatching { wrongKey.getOrNull()?.close() }

        // And the right key still reads what was written.
        val reopened = DiaryDatabase.openWithKey(context, name, key)
        assertEquals(listOf("e1"), EventStore(reopened).peek().map { it.eventId })
        reopened.close()
    }

    @Test
    fun `a missing or unreadable wrapped key is fail-closed on the device keystore R12-A2-08`() {
        val keyFile = File(context.noBackupFilesDir, DatabaseKeyVault.FILE_NAME)
        val original = if (keyFile.exists()) keyFile.readBytes() else null
        try {
            // A database exists but its wrapped key is gone (Keystore wipe or a file lost
            // in a restore): the vault must refuse to mint a new key beside the old
            // ciphertext, because that would open an empty diary next to the real one.
            keyFile.delete()
            val missing = DatabaseKeyVault.loadOrCreate(context, databaseExists = true)
            assertEquals(DatabaseKeyState.CorruptedOrWiped, missing)
            assertFalse("no fresh key may be minted beside an existing database", keyFile.exists())

            // A key file that the device Keystore cannot unwrap must also fail closed rather
            // than being repaired into a new key.
            keyFile.parentFile?.mkdirs()
            keyFile.writeText("not ciphertext from this Keystore")
            val corrupt = DatabaseKeyVault.loadOrCreate(context, databaseExists = false)
            assertEquals(DatabaseKeyState.CorruptedOrWiped, corrupt)
        } finally {
            if (original != null) keyFile.writeBytes(original) else keyFile.delete()
        }
    }

    private fun pragmaLong(
        database: PhoneDiaryDatabase,
        pragma: String,
    ): Long =
        database.openHelper.readableDatabase.query("PRAGMA $pragma").use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else -1L
        }

    private fun textPragma(
        database: PhoneDiaryDatabase,
        pragma: String,
    ): String =
        database.openHelper.readableDatabase.query("PRAGMA $pragma").use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else ""
        }

    private fun containsMarker(file: File): Boolean {
        if (!file.exists()) return false
        val bytes = file.readBytes()
        return bytes.toString(Charsets.ISO_8859_1).contains(marker)
    }

    private fun randomKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
}
