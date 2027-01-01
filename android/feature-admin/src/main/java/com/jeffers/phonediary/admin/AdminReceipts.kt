package com.jeffers.phonediary.admin

import android.content.BroadcastReceiver
import android.content.Context
import android.util.Log
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.guard.Syncs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
     * Queues the receipt and, when a broadcast leash is available, tries to flush it.
     *
     * Best effort in every direction: a store that will not open, a phone that is not paired and
     * a sync that times out are all facts about this moment, not reasons to crash the system's
     * device-admin dialog.
     *
     * The sync is started only when the caller passed a `goAsync()` pending result to hold the
     * process open: a receipt written outside a broadcast has no leash to run inside, and
     * pretending it does would be an upload the platform may kill halfway.
     */
    fun record(
        context: Context,
        type: String,
        pending: BroadcastReceiver.PendingResult? = null,
    ) {
        val appContext = context.applicationContext
        if (pending != null || android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            FLUSH_SCOPE.launch {
                try {
                    val queued = queueEvent(appContext, type)
                    if (queued && pending != null) {
                        runExpeditedSync(appContext)
                    }
                } finally {
                    runCatching { pending?.finish() }
                }
            }
            return
        }
        queueEvent(appContext, type)
    }

    /**
     * Runs optional pre-queue work (such as writing a local receipt), appends the admin event,
     * and flushes on [Dispatchers.IO], always finishing [pending] in `finally`.
     */
    fun recordAsync(
        context: Context,
        type: String,
        pending: BroadcastReceiver.PendingResult? = null,
        beforeQueue: (() -> Unit)? = null,
    ): Job {
        val appContext = context.applicationContext
        return FLUSH_SCOPE.launch {
            try {
                beforeQueue?.invoke()
                val queued = queueEvent(appContext, type)
                if (queued && pending != null) {
                    runExpeditedSync(appContext)
                }
            } finally {
                runCatching { pending?.finish() }
            }
        }
    }

    /** Runs a short receiver task on [Dispatchers.IO] and finishes [pending] when done. */
    fun runOffMain(
        pending: BroadcastReceiver.PendingResult? = null,
        block: () -> Unit,
    ): Job =
        FLUSH_SCOPE.launch {
            try {
                block()
            } finally {
                runCatching { pending?.finish() }
            }
        }

    private fun queueEvent(
        context: Context,
        type: String,
    ): Boolean {
        val event =
            event(
                type = type,
                observedAt = Instant.now().toString(),
                deviceName = runCatching { DeviceStore(context).load()?.deviceName.orEmpty() }.getOrDefault(""),
            )
        return runCatching {
            EventStore(context).append(event)
            true
        }.onFailure { error ->
            Log.w(TAG, "could not queue $type", error)
        }.getOrDefault(false)
    }

    private suspend fun runExpeditedSync(appContext: Context) {
        UserSpaceAdminState.syncOnce(FLUSH_TIMEOUT_MILLIS) {
            runCatching { Syncs.runNow(appContext) }
                .onFailure { error -> Log.i(TAG, "expedited sync did not finish: ${error.message}") }
        }
    }

    /**
     * Runs one expedited sync, giving up after [FLUSH_TIMEOUT_MILLIS], and never runs two.
     *
     * Two admin callbacks can arrive back to back (the request and the completion of a
     * deactivation, or a repeated removal after a retried broadcast), and two overlapping
     * syncs of the same queue is the race the sync gate exists to prevent: both would upload
     * the same batch and both would trim it, and the second trim deletes events that were
     * never in its envelope. [UserSpaceAdminState.syncOnce] keeps one in flight and makes a
     * second caller wait for it rather than start another.
     *
     * Runs off the main thread and finishes [pending] when it settles: the platform keeps the
     * process alive while the pending result is open, which is the whole reason a receiver may
     * do this work at all after returning.
     *
     * @return the job, so a test can wait for it. A timeout is not a lost event: the row is
     *   already in the queue and the next scheduled run settles it.
     */
    fun flush(
        context: Context,
        pending: BroadcastReceiver.PendingResult,
    ): Job {
        val appContext = context.applicationContext
        return FLUSH_SCOPE.launch {
            try {
                runExpeditedSync(appContext)
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    private val FLUSH_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val TAG = "PD_ADMIN"
}
