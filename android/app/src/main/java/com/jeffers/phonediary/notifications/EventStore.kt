package com.jeffers.phonediary.notifications

import android.content.Context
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
class EventStore(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val file = File(context.noBackupFilesDir, "events.json")
    private val serializer = ListSerializer(DeviceEvent.serializer())

    fun append(event: DeviceEvent) {
        val existing = peekAll().toMutableList()
        existing.add(event)

        while (existing.size > SyncLimits.MAX_EVENTS) {
            existing.removeAt(0)
        }

        write(existing)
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
        runCatching {
            CaptureLog
                .forContext(appContext)
                .record(event.eventType, CaptureLog.labelFor(event, appContext))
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
        val existing = peekAll().toMutableList()
        val index = existing.indexOfFirst { it.notificationKey() == notificationKey }

        if (index >= 0) {
            val previousHash = existing[index].contentHash()
            val newHash = event.contentHash()
            if (previousHash != null && previousHash == newHash) return // nothing changed
            existing[index] = event
            write(existing)
            recordReceipt(event)
            return
        }

        existing.add(event)
        while (existing.size > SyncLimits.MAX_EVENTS) {
            existing.removeAt(0)
        }
        write(existing)
        recordReceipt(event)
    }

    fun peek(max: Int = SyncLimits.MAX_EVENTS): List<DeviceEvent> = peekAll().take(max)

    /**
     * Removes the events that were sent. Called only after the server accepted
     * the batch: a failed upload keeps everything, so nothing is lost to a
     * network blip.
     */
    fun removeFirst(count: Int) {
        val existing = peekAll().toMutableList()
        repeat(count.coerceAtMost(existing.size)) { existing.removeAt(0) }
        write(existing)
    }

    fun size(): Int = peekAll().size

    fun clear() {
        file.delete()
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
            if (!file.exists()) {
                emptyList()
            } else {
                SyncJson.decodeFromString(serializer, file.readText())
            }
        }.getOrDefault(emptyList())

    private fun write(events: List<DeviceEvent>) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(SyncJson.encodeToString(serializer, events))
        }
    }
}
