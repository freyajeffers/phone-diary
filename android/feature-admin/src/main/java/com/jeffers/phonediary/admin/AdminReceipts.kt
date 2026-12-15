package com.jeffers.phonediary.admin

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.guard.Syncs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * The device-admin tier's two moments, as events a parent can read (R12-A1-06).
 *
 * An ordinary install can offer one deterrence: Android has to ask before the app is removed
 * while a device administrator is active, and that extra decision is the whole feature. The
 * two facts worth telling a family are the request and the completed deactivation, and they
 * used to be written only to the phone's own receipt — which is erased by the uninstall that
 * follows a deactivation, so the one event that says "the guard came off" disappeared with the
 * guard. A parent reading the diary afterwards saw a phone that simply stopped.
 *
 * These are ordinary queued events, not a side channel: the queue settles them like any other
 * row, they are in the server's closed event vocabulary, and they are in the queue's reserved
 * lane, so a flood of notifications cannot evict them. The attempt to flush is expedited and
 * bounded, because the callback that writes them is on a ten-second leash — a receiver that
 * blocks past it is a receiver the platform kills.
 */
object AdminReceipts {
    /** A device administrator was switched on. */
    const val ACTIVATED = "ADMIN_ACTIVATED"

    /** Someone answered the system dialog asking to switch it off. */
    const val DEACTIVATE_REQUESTED = "ADMIN_DEACTIVATE_REQUESTED"

    /** It is off: the app can now be removed in one tap. */
    const val DEACTIVATED = "ADMIN_DEACTIVATED"

    /**
     * How long the flush may take inside a broadcast callback.
     *
     * `goAsync()` gives ten seconds before the platform gives up on the receiver, and the
     * callback has to finish the receipt *and* return. Six leaves room for the store write and
     * the return path, and a sync that has not finished by then is already queued for the next
     * scheduled run — losing the wait is not losing the event.
     */
    const val FLUSH_TIMEOUT_MILLIS = 6_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The event, as the wire sees it.
     *
     * `payload.when` is the moment the system callback ran, as an ISO-8601 instant, so a parent
     * reading two receipts can tell a request that was cancelled from one that completed.
     */
    fun event(
        type: String,
        observedAt: String,
        deviceName: String,
    ): DeviceEvent =
        DeviceEvent(
            eventId = UUID.randomUUID().toString(),
            eventType = type,
            observedAt = observedAt,
            payload =
                buildJsonObject {
                    // The phone's own name for itself: "Guard off" with no idea which phone is
                    // not a receipt a family can act on.
                    put("device_name", deviceName)
                    put("when", observedAt)
                },
        )

    /**
     * Queues the receipt and tries to flush it before the callback ends.
     *
     * Best effort in every direction: a store that will not open, a phone that is not paired and
     * a sync that times out are all facts about this moment, not reasons to crash the system's
     * device-admin dialog.
     */
    fun record(
        context: Context,
        type: String,
    ) {
        val event =
            event(
                type = type,
                observedAt = Instant.now().toString(),
                deviceName = runCatching { DeviceStore(context).load()?.deviceName.orEmpty() }.getOrDefault(""),
            )
        val queued =
            runCatching {
                EventStore(context).append(event)
                true
            }.onFailure { error ->
                Log.w(TAG, "could not queue $type", error)
            }.getOrDefault(false)
        if (queued) flush(context)
    }

    /**
     * Runs one expedited sync, giving up after [FLUSH_TIMEOUT_MILLIS].
     *
     * Started on its own dispatcher rather than the caller's: `Syncs.runNow` performs network
     * and database work, and both callbacks that reach this are on the main thread.
     */
    fun flush(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            val finished =
                withTimeoutOrNull(FLUSH_TIMEOUT_MILLIS) {
                    runCatching { Syncs.runNow(appContext) }
                        .onFailure { error -> Log.i(TAG, "expedited sync did not finish: ${error.message}") }
                }
            if (finished == null) {
                Log.i(TAG, "expedited sync still running after ${FLUSH_TIMEOUT_MILLIS}ms; the queue keeps it")
            }
        }
    }

    private const val TAG = "PD_ADMIN"
}
