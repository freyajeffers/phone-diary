package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.db.LegacyMigration
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The one-time cutover from the JSON files.
 *
 * The properties that matter: everything is imported, the plaintext is gone afterwards,
 * a second run cannot duplicate what the first one imported, and a file that cannot be
 * parsed is left alone rather than deleted along with whatever it held.
 */
@RunWith(RobolectricTestRunner::class)
class LegacyMigrationTest {
    @get:Rule
    val storage = StorageRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun legacy(name: String): File = File(context.noBackupFilesDir, name)

    private fun writeEvents(vararg ids: String) {
        val events =
            ids.map { id ->
                DeviceEvent(
                    eventId = id,
                    eventType = "SCREEN_TEXT",
                    observedAt = "2026-11-30T00:00:00Z",
                    payload = JsonObject(emptyMap()),
                )
            }
        legacy(LegacyMigration.EVENTS_FILE)
            .writeText(SyncJson.encodeToString(ListSerializer(DeviceEvent.serializer()), events))
    }

    private fun writePolicy(revision: Int) {
        val policy =
            StoredPolicy(
                revision = revision,
                keyId = "key",
                signingKeyPem = "pem",
                canonical = "{}",
                body = "{}",
                appliedAtEpochMillis = revision.toLong(),
            )
        legacy(LegacyMigration.POLICY_FILE)
            .writeText(Json.encodeToString(StoredPolicy.serializer(), policy))
    }

    private fun writeCaptures(vararg labels: String) {
        val records = labels.mapIndexed { index, label -> CaptureRecord(1_700_000_000_000L + index, "BOOT", label) }
        legacy(LegacyMigration.CAPTURES_FILE)
            .writeText(Json.encodeToString(ListSerializer(CaptureRecord.serializer()), records))
    }

    @Test
    fun `the queue, the policy and the receipt are imported and the files are erased`() {
        writeEvents("e1", "e2")
        writePolicy(4)
        writeCaptures("first", "second")

        LegacyMigration.migrate(context, storage.database)

        assertEquals(listOf("e1", "e2"), EventStore(storage.database).peek().map { it.eventId })
        assertEquals(4, PolicyStore(storage.database).load()?.revision)
        assertEquals(listOf("second", "first"), CaptureLog(storage.database).all().map { it.label })

        for (name in listOf(LegacyMigration.EVENTS_FILE, LegacyMigration.POLICY_FILE, LegacyMigration.CAPTURES_FILE)) {
            assertFalse("$name must not survive the cutover", legacy(name).exists())
        }
    }

    @Test
    fun `importing the same file twice cannot duplicate an event`() {
        writeEvents("e1", "e2")
        LegacyMigration.migrate(context, storage.database)

        // A restored backup writes the file back into noBackupFilesDir; the marker row says
        // the cutover already ran, and the unique event id is what makes the second import
        // harmless rather than a doubled queue.
        writeEvents("e1", "e2")
        LegacyMigration.migrate(context, storage.database)

        assertEquals(2, EventStore(storage.database).size())
    }

    @Test
    fun `an unreadable file is left in place and the others still import`() {
        legacy(LegacyMigration.POLICY_FILE).writeText("{ this is not the policy that was signed")
        writeEvents("e1")

        LegacyMigration.migrate(context, storage.database)

        assertEquals("the queue must still be imported", 1, EventStore(storage.database).size())
        assertTrue("a file that could not be parsed must not be deleted", legacy(LegacyMigration.POLICY_FILE).exists())
        assertFalse(legacy(LegacyMigration.EVENTS_FILE).exists())
    }

    @Test
    fun `a missing file set is a no-op`() {
        LegacyMigration.migrate(context, storage.database)

        assertEquals(0, EventStore(storage.database).size())
        assertEquals(null, PolicyStore(storage.database).load())
        assertTrue(CaptureLog(storage.database).all().isEmpty())
    }

    @Test
    fun `an empty list is imported as nothing and still erased`() {
        writeEvents()

        LegacyMigration.migrate(context, storage.database)

        assertEquals(0, EventStore(storage.database).size())
        assertFalse(legacy(LegacyMigration.EVENTS_FILE).exists())
    }
}
