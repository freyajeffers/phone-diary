package com.jeffers.phonediary.data

import android.content.Context
import android.os.SystemClock
import com.jeffers.phonediary.security.BootCount
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The phone's monotonic reading at the moment an event was captured (R6-07).
 *
 * `observed_at` is the phone's wall clock, which is a claim the phone can get wrong or a
 * user can change. `elapsedRealtime` is monotonic inside one boot and `BOOT_COUNT` says which
 * boot that was, so two events can be ordered without believing the wall clock at all. The
 * server anchors retention to its own `received_at`; this half is what lets a backlog and a
 * wrong clock be told apart later.
 *
 * [BootCount.UNKNOWN] is carried as-is rather than guessed at: a phone that will not say which
 * boot this is has said something worth recording.
 */
data class MonotonicReading(
    val elapsedRealtimeMs: Long,
    val bootCount: Long,
)

object MonotonicStamp {
    /** The payload key the reading travels under. Never overwrites one already there. */
    const val PAYLOAD_KEY: String = "capture_monotonic"
    private const val ELAPSED_KEY: String = "elapsed_realtime_ms"
    private const val BOOT_KEY: String = "boot_count"

    fun fromContext(context: Context): MonotonicReading =
        MonotonicReading(
            elapsedRealtimeMs = SystemClock.elapsedRealtime(),
            bootCount = BootCount.read(context),
        )

    /**
     * Returns [event] with the reading attached, or unchanged when it already carries one.
     *
     * A reading taken when the event was captured must survive a later re-encode; replacing it
     * with a fresh one would say the event happened when it was uploaded.
     */
    fun attach(
        event: DeviceEvent,
        reading: MonotonicReading,
    ): DeviceEvent {
        if (event.payload.containsKey(PAYLOAD_KEY)) return event
        val payload =
            buildJsonObject {
                event.payload.forEach { (key, value) -> put(key, value) }
                put(
                    PAYLOAD_KEY,
                    buildJsonObject {
                        put(ELAPSED_KEY, JsonPrimitive(reading.elapsedRealtimeMs))
                        put(BOOT_KEY, JsonPrimitive(reading.bootCount))
                    },
                )
            }
        return event.copy(payload = payload)
    }

    /** Reads a reading back out of a payload, or null when the event has none. */
    fun read(payload: JsonObject): MonotonicReading? {
        val block = payload[PAYLOAD_KEY] as? JsonObject ?: return null
        val elapsed = (block[ELAPSED_KEY] as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
        val boot = (block[BOOT_KEY] as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
        return MonotonicReading(elapsed, boot)
    }
}
