package com.jeffers.phonediary.notifications

import android.content.Context
import com.jeffers.phonediary.data.AtomicFileStore
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.SyncJson
import com.jeffers.phonediary.data.SyncLimits
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Collected events waiting to be uploaded.
 *
 * A file rather than a database: the volume is small (a day of notifications is
 * hundreds of rows, not millions), the access pattern is append-and-drain, and
 * the encode/decode path is the same one the wire uses — which means a
 * serialization fault shows up as a failed upload instead of as data quietly
 * missing from a table.
 *
 * Capped at the server's per-batch limit: once full, the oldest events are
 * dropped rather than the newest, because a parent looking at the diary cares
 * more about what just happened.
 */
class EventStore private constructor(
    private val file: File,
    private val appContext: Context?,
) {
    constructor(context: Context) : this(
        File(context.noBackupFilesDir, "events.json"),
        context.applicationContext,
    )

    constructor(file: File) : this(file, null)

    private val serializer = ListSerializer(DeviceEvent.serializer())

    fun append(event: DeviceEvent) {
        runCatching {
            AtomicFileStore.withLock(file) {
                val existing = peekAllLocked().toMutableList()
                existing.add(event)

                while (existing.size > SyncLimits.MAX_EVENTS) {
                    existing.removeAt(0)
                }

                writeLocked(existing)
            }
        }
        recordReceipt(event)
    }

    /**
     * The phone's own receipt of what it recorded, kept for the child.
     *
     * Every capture path funnels through this class, so one line here covers all of
     * them — and a capture must never fail because its receipt could not be written,
     * hence the swallow.
     */
    private fun recordReceipt(event: DeviceEvent) {
        val context = appContext ?: return
        runCatching {
            CaptureLog
                .forContext(context)
                .record(event.eventType, CaptureLog.labelFor(event, context))
        }
    }

    /**
     * Appends, or replaces a queued event carrying the same notification key.
     *
     * Without this, one chat conversation produces an event per message and the
     * upload becomes a flood of near-identical rows. Identification is the
     * platform's notification key; [contentHash] decides whether the update is
     * actually different, so an app re-posting an unchanged notification is not
     * recorded twice.
     */
    fun appendOrReplace(
        notificationKey: String,
        event: DeviceEvent,
    ) {
        val changed =
            runCatching {
                AtomicFileStore.withLock(file) {
                    val existing = peekAllLocked().toMutableList()
                    val index = existing.indexOfFirst { it.notificationKey() == notificationKey }

                    if (index >= 0) {
                        val previousHash = existing[index].contentHash()
                        val newHash = event.contentHash()
                        if (previousHash != null && previousHash == newHash) return@withLock false
                        existing[index] = event
                    } else {
                        existing.add(event)
                        while (existing.size > SyncLimits.MAX_EVENTS) {
                            existing.removeAt(0)
                        }
                    }
                    writeLocked(existing)
                    true
                }
            }.getOrDefault(false)
        if (changed) recordReceipt(event)
    }

    fun peek(max: Int = SyncLimits.MAX_EVENTS): List<DeviceEvent> = peekAll().take(max)

    /**
     * Removes events the server has finished with — stored, or discarded for good.
     *
     * Called only after an upload came back, never on a failed one: a network blip keeps
     * everything, so nothing is lost to it. How far the queue may advance is
     * [com.jeffers.phonediary.sync.QueueAdvance]'s decision, not this class's.
     */
    fun removeFirst(count: Int) {
        runCatching {
            AtomicFileStore.withLock(file) {
                val existing = peekAllLocked().toMutableList()
                repeat(count.coerceAtMost(existing.size)) { existing.removeAt(0) }
                writeLocked(existing)
            }
        }
    }

    fun size(): Int = peekAll().size

    fun clear() {
        AtomicFileStore.delete(file)
    }

    private fun DeviceEvent.payloadObject(): JsonObject? = payload as? JsonObject

    private fun DeviceEvent.notificationKey(): String? =
        payloadObject()
            ?.get("notification_key")
            ?.jsonPrimitive
            ?.contentOrNull

    private fun DeviceEvent.contentHash(): String? =
        payloadObject()
            ?.get("content_hash")
            ?.jsonPrimitive
            ?.contentOrNull

    private fun peekAll(): List<DeviceEvent> =
        runCatching {
            AtomicFileStore.withLock(file) { peekAllLocked() }
        }.getOrDefault(emptyList())

    private fun peekAllLocked(): List<DeviceEvent> {
        val encoded = AtomicFileStore.readTextLocked(file) ?: return emptyList()
        return SyncJson.decodeFromString(serializer, encoded)
    }

    private fun writeLocked(events: List<DeviceEvent>) {
        AtomicFileStore.writeTextLocked(file, SyncJson.encodeToString(serializer, events))
    }
}
