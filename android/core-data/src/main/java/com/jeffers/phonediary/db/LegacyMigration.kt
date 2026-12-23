package com.jeffers.phonediary.db

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.data.CaptureRecord
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.StoredPolicy
import com.jeffers.phonediary.data.SyncJson
import com.jeffers.phonediary.data.SyncLimits
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Imports the JSON files the app used before the encrypted store existed.
 *
 * The import runs inside one transaction, so a crash leaves either all of it or none of
 * it; then each file that was read in full is overwritten and deleted by [SecureErase].
 * The marker row is written in the same transaction as the data, so the database can say
 * afterwards that the cutover happened — but the import does not depend on the marker:
 * keeping it idempotent (an event id is unique) means a file that reappears, as it does
 * when an old backup is restored, is imported rather than silently erased.
 *
 * A file that cannot be parsed is **not** erased. It is the only copy of whatever it
 * holds, and a migration that deleted it would destroy the data and the evidence in one
 * step. It is logged instead, and the app carries on with an empty queue.
 */
object LegacyMigration {
    const val EVENTS_FILE = "events.json"
    const val POLICY_FILE = "policy.json"
    const val CAPTURES_FILE = "captures.json"
    const val MARKER = "legacy_json_migration"

    private const val TAG = "PD_MIGRATE"

    private val policyJson = Json { ignoreUnknownKeys = true }

    fun migrate(
        context: Context,
        database: PhoneDiaryDatabase,
    ) {
        val directory = context.noBackupFilesDir
        val eventsFile = File(directory, EVENTS_FILE)
        val policyFile = File(directory, POLICY_FILE)
        val capturesFile = File(directory, CAPTURES_FILE)
        if (!eventsFile.exists() && !policyFile.exists() && !capturesFile.exists()) return

        val events = read(eventsFile, ::decodeEvents)
        val policy = read(policyFile, ::decodePolicy)
        val captures = read(capturesFile, ::decodeCaptures)

        database.runInTransaction {
            events?.forEach { event -> DiaryWrites.append(database, event.toRow()) }
            database.events().trim(SyncLimits.MAX_EVENTS)
            policy?.let { database.policy().put(it.toRow()) }
            captures?.forEach { record -> DiaryWrites.recordCapture(database, record.toRow()) }
            database.meta().put(MetaRow(MARKER, "1"))
        }

        listOfNotNull(
            eventsFile.takeIf { events != null },
            policyFile.takeIf { policy != null },
            capturesFile.takeIf { captures != null },
        ).forEach { SecureErase.erase(it) }

        Log.i(
            TAG,
            "legacy import: events=${events?.size ?: -1} policy=${policy != null} captures=${captures?.size ?: -1}",
        )
    }

    private fun <T> read(
        file: File,
        decode: (String) -> T,
    ): T? {
        if (!file.exists()) return null
        return runCatching { decode(file.readText(Charsets.UTF_8)) }
            .onFailure { Log.e(TAG, "could not read ${file.name}; leaving it in place", it) }
            .getOrNull()
    }

    private val eventSerializer = ListSerializer(DeviceEvent.serializer())
    private val captureSerializer = ListSerializer(CaptureRecord.serializer())

    private fun decodeEvents(text: String): List<DeviceEvent> = SyncJson.decodeFromString(eventSerializer, text)

    private fun decodePolicy(text: String): StoredPolicy = policyJson.decodeFromString(StoredPolicy.serializer(), text)

    private fun decodeCaptures(text: String): List<CaptureRecord> = Json.decodeFromString(captureSerializer, text)
}
