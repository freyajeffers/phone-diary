package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import com.jeffers.phonediary.db.contentHash
import com.jeffers.phonediary.db.encoded
import com.jeffers.phonediary.db.notificationKey
import com.jeffers.phonediary.db.toEvent
import com.jeffers.phonediary.db.toRow

/**
 * Collected events waiting to be uploaded.
 *
 * A queue in the encrypted database rather than a JSON file: the volume is still small (a
 * day of notifications is hundreds of rows), the access pattern is still append-and-drain,
 * but the queue now shares the store's encryption, transactions and single writer with
 * the policy and the receipt instead of being re-read, re-parsed and re-written whole on
 * every append.
 *
 * Capped at the server's per-batch limit: once full, the oldest events are dropped rather
 * than the newest, because a parent looking at the diary cares more about what just
 * happened.
 */
class EventStore private constructor(
    private val database: PhoneDiaryDatabase?,
    private val appContext: Context?,
) {
    /** Production: the app-wide encrypted store, opened on first use. */
    constructor(context: Context) : this(null, context.applicationContext)

    /** Tests and callers that already hold the store. */
    constructor(database: PhoneDiaryDatabase) : this(database, null)

    fun append(event: DeviceEvent) {
        runCatching {
            val db = requireDatabase()
            db.runInTransaction {
                db.events().insert(event.toRow())
                db.events().trim(SyncLimits.MAX_EVENTS)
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
                val db = requireDatabase()
                var replaced = false
                db.runInTransaction {
                    val events = db.events()
                    val existing = events.firstSeqForKey(notificationKey)
                    if (existing == null) {
                        events.insert(event.toRow())
                        events.trim(SyncLimits.MAX_EVENTS)
                        replaced = true
                    } else {
                        val previous = events.contentHashAt(existing)
                        val fresh = event.contentHash()
                        if (previous == null || previous != fresh) {
                            events.replace(existing, event.eventType, fresh, event.encoded)
                            replaced = true
                        }
                    }
                }
                replaced
            }.getOrDefault(false)
        if (changed) recordReceipt(event)
    }

    fun peek(max: Int = SyncLimits.MAX_EVENTS): List<DeviceEvent> =
        runCatching {
            requireDatabase().events().oldest(max).mapNotNull { row ->
                runCatching { row.toEvent() }
                    .onFailure { Log.w(TAG, "dropping an event that will not decode", it) }
                    .getOrNull()
            }
        }.getOrDefault(emptyList())

    /**
     * Removes events the server has finished with — stored, or discarded for good.
     *
     * Called only after an upload came back, never on a failed one: a network blip keeps
     * everything, so nothing is lost to it. How far the queue may advance is
     * [com.jeffers.phonediary.sync.QueueAdvance]'s decision, not this class's.
     */
    fun removeFirst(count: Int) {
        runCatching { requireDatabase().events().deleteOldest(count) }
    }

    fun size(): Int = runCatching { requireDatabase().events().count() }.getOrDefault(0)

    /**
     * Removes events the server will never accept, and says so on the phone's own receipt.
     *
     * A dropped event is the one loss the queue cannot hide, so it is recorded where the
     * child can read it: the receipt names the kind of event and the time, never its
     * content. Holding a row the server refuses forever is worse than saying it was
     * lost — that is how one bad row stops a whole diary.
     *
     * @return how many rows were actually removed
     */
    fun quarantine(events: List<DeviceEvent>): Int {
        if (events.isEmpty()) return 0
        val removed =
            runCatching {
                requireDatabase().events().deleteByEventIds(events.map { it.eventId })
            }.getOrDefault(0)
        if (removed > 0) {
            val context = appContext
            if (context != null) {
                val log = CaptureLog.forContext(context)
                events.forEach { event ->
                    runCatching {
                        // The type says what happened to it; the label is the same
                        // content-free app or category every other receipt carries.
                        log.record(DROPPED, CaptureLog.labelFor(event, context))
                    }
                }
            }
        }
        return removed
    }

    fun clear() {
        runCatching { requireDatabase().events().clear() }
    }

    private fun requireDatabase(): PhoneDiaryDatabase =
        database ?: DiaryDatabase.get(checkNotNull(appContext) { "EventStore has neither a store nor a context" })

    private companion object {
        const val TAG = "PD_EVENTS"

        /** The receipt's type string for an event the server would never accept. */
        const val DROPPED = "SYNC_EVENT_DROPPED"
    }
}
