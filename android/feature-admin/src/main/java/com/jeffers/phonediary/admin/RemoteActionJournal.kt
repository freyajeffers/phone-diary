package com.jeffers.phonediary.admin

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * The on-device journal of every remote action the phone considered (R9-CR-03, R10-ADV8-04).
 *
 * A journal that only exists in the event queue is not an audit trail: the queue is drained,
 * capped, and uploaded, and a phone that is wiped or reset loses it with everything else. This
 * is a local, append-only log in `noBackupFilesDir` — excluded from backup, removed only when
 * the app is removed, and readable after a reboot because the process death that reboots the
 * phone does not touch the file.
 *
 * One line per decision, honored or dropped:
 *
 * - [actionId] is the command's id (or a deterministic id for a local cancellation);
 * - [verification] is `verified`, `signature_only`, or `rejected:<reason>` — the phone must be
 *   able to answer "did I actually check the log entry?" without re-reading the command;
 * - [activatedAtMs]/[expiresAtMs] are when an honored action took effect and when its window
 *   ends (the stop's 72 hours, the wipe's 24-hour deadline);
 * - [outcome]/[outcomeAtMs] are what happened and when: scheduled, cancelled, executed, or
 *   dropped. A drop carries the refusal reason in [detail].
 *
 * The file is appended and fsynced, so a crash mid-write cannot lose the previous line; a torn
 * trailing line is ignored on read rather than failing the whole journal.
 */
@Serializable
data class RemoteActionRecord(
    val actionId: String,
    val kind: String,
    val commandId: String? = null,
    val deviceId: String? = null,
    val verification: String,
    val activatedAtMs: Long,
    val expiresAtMs: Long? = null,
    val outcome: String,
    val outcomeAtMs: Long,
    val detail: String? = null,
)

interface RemoteActionJournal {
    fun append(record: RemoteActionRecord)

    /** Every record in order, oldest first. Malformed trailing lines are skipped. */
    fun all(): List<RemoteActionRecord>
}

/** Tests and callers that want to inspect the decisions without a file. */
class InMemoryRemoteActionJournal : RemoteActionJournal {
    private val entries = mutableListOf<RemoteActionRecord>()

    @Synchronized
    override fun append(record: RemoteActionRecord) {
        entries.add(record)
    }

    @Synchronized
    override fun all(): List<RemoteActionRecord> = entries.toList()
}

/**
 * An append-only JSON-lines journal. Pure JVM (no Android types) so it can be exercised by the
 * unit tests; the only Android-aware part is choosing the file, in [forContext].
 */
class FileRemoteActionJournal(
    private val file: File,
) : RemoteActionJournal {
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

    @Synchronized
    override fun append(record: RemoteActionRecord) {
        val line = json.encodeToString(record) + "\n"
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { output ->
            output.write(line.toByteArray(Charsets.UTF_8))
            output.flush()
            output.fd.sync()
        }
    }

    @Synchronized
    override fun all(): List<RemoteActionRecord> {
        if (!file.exists()) return emptyList()
        return file.readLines().mapNotNull { line ->
            if (line.isBlank()) return@mapNotNull null
            runCatching { json.decodeFromString<RemoteActionRecord>(line) }.getOrNull()
        }
    }
}

/** Where the journal lives on a device: private, never backed up, gone only with the app. */
object RemoteActionJournalStore {
    private const val FILE_NAME = "remote_action_journal.jsonl"

    fun forContext(context: Context): RemoteActionJournal =
        FileRemoteActionJournal(File(context.applicationContext.noBackupFilesDir, FILE_NAME))
}
