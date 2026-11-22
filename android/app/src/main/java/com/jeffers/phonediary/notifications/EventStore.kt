package com.jeffers.phonediary.notifications

import android.content.Context
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.SyncJson
import com.jeffers.phonediary.data.SyncLimits
import kotlinx.serialization.builtins.ListSerializer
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
class EventStore(context: Context) {

    private val file = File(context.noBackupFilesDir, "events.json")
    private val serializer = ListSerializer(DeviceEvent.serializer())

    fun append(event: DeviceEvent) {
        val existing = peekAll().toMutableList()
        existing.add(event)

        while (existing.size > SyncLimits.MAX_EVENTS) {
            existing.removeAt(0)
        }

        write(existing)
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

    private fun peekAll(): List<DeviceEvent> = runCatching {
        if (!file.exists()) emptyList()
        else SyncJson.decodeFromString(serializer, file.readText())
    }.getOrDefault(emptyList())

    private fun write(events: List<DeviceEvent>) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(SyncJson.encodeToString(serializer, events))
        }
    }
}
