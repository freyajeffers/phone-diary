package com.jeffers.phonediary

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.db.DiaryDatabase
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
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
 * that the bytes on disk are ciphertext. This test opens a real SQLCipher database with a
 * random key, writes through the same facade the app uses, and looks at the file; then it
 * proves the key is load-bearing by opening the same file with a different one.
 *
 * It uses its own database name and its own key, so it never reads or writes the phone's
 * diary.
 */
@RunWith(AndroidJUnit4::class)
class EncryptedDatabaseOnDeviceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val name = "instrumented-encryption.db"

    @After
    fun cleanUp() {
        listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
            File("${context.getDatabasePath(name).path}$suffix").delete()
        }
    }

    @Test
    fun `the database file is ciphertext and the key is what opens it`() {
        val key = randomKey()
        val database = DiaryDatabase.openWithKey(context, name, key)

        EventStore(database).append(
            DeviceEvent(
                eventId = "e1",
                eventType = "SCREEN_TEXT",
                observedAt = "2026-11-30T00:00:00Z",
                payload = JsonObject(mapOf("text" to kotlinx.serialization.json.JsonPrimitive("private"))),
            ),
        )
        assertEquals(1, EventStore(database).size())

        val engine =
            database.openHelper.readableDatabase
                .query("PRAGMA cipher_version")
                .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        assertTrue("SQLCipher must be the engine, not framework SQLite: $engine", !engine.isNullOrBlank())

        database.close()

        val file = context.getDatabasePath(name)
        assertTrue("the database file must exist", file.exists())
        val header = file.readBytes().copyOfRange(0, 16)
        assertNotEquals(
            "a SQLCipher database must not start with the plaintext SQLite header",
            "SQLite format 3\u0000",
            String(header, Charsets.ISO_8859_1),
        )

        // The key is load-bearing: the same bytes with a different key must not open.
        val wrongKeyOpened = runCatching { DiaryDatabase.openWithKey(context, name, randomKey()) }
        assertTrue("a wrong key must not open the database", wrongKeyOpened.isFailure)

        // And the right key still reads what was written.
        val reopened = DiaryDatabase.openWithKey(context, name, key)
        assertEquals(listOf("e1"), EventStore(reopened).peek().map { it.eventId })
        reopened.close()
    }

    private fun randomKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
}
