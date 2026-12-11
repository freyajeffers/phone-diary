package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.MetaRow
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import com.jeffers.phonediary.db.contentHash
import com.jeffers.phonediary.db.encoded
import com.jeffers.phonediary.db.notificationKey
import com.jeffers.phonediary.db.toEvent
import com.jeffers.phonediary.db.toRow
import java.time.Instant
import java.util.UUID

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
 * happened — but only from the part of the queue that may be dropped, and never silently
 * (see [QueueOverflow]).
 */
class EventStore private constructor(
    private val database: PhoneDiaryDatabase?,
    private val appContext: Context?,
    /**
     * Where the monotonic `local_seq` comes from, and where an overflow receipt is signed.
     *
     * Injected so the ordering rule and the receipt are testable without Room or a Keystore:
     * the queue's storage is a detail, the sequence is the contract.
     */
    private val signer: OverflowSigner? = null,
) {
    /** Production: the app-wide encrypted store, opened on first use. */
    constructor(context: Context) : this(null, context.applicationContext, DeviceOverflowSigner(context.applicationContext))

    /** Tests and callers that already hold the store. */
    constructor(database: PhoneDiaryDatabase) : this(database, null, null)

    fun append(event: DeviceEvent) {
        runCatching {
            val db = requireDatabase()
            db.runInTransaction {
                // Stamped before it is stored, so what the queue holds and what the wire
                // carries are the same number — a batch that had to renumber would prove
                // nothing about the order the phone recorded things in.
                val stamped = event.copy(localSeq = allocateLocalSeq(db))
                db.events().insert(stamped.toRow())
                makeRoom(db)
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
                        events.insert(event.copy(localSeq = allocateLocalSeq(db)).toRow())
                        makeRoom(db)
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
     * The next `local_seq`, for an event that is sent without being queued.
     *
     * The location sample is built in memory on every sync and never stored, so it cannot take
     * its number from a row. Allocating from the same counter keeps the sequence strictly
     * increasing across both kinds, and a burned number is harmless: a gap says "an event was
     * allocated and not kept", which is true.
     */
    fun reserveLocalSeq(): Long {
        val db = runCatching { requireDatabase() }.getOrNull() ?: return 0L
        return runCatching { db.runInTransaction<Long> { allocateLocalSeq(db) } }.getOrDefault(0L)
    }

    /**
     * Trims the queue to its cap without touching the reserved lane, and records the loss.
     *
     * Called inside the caller's transaction, and **after** the inserted row, so the count it
     * reports is what actually went. The summary is written before the delete rather than
     * after: a crash between the two would otherwise leave a queue that was trimmed with
     * nothing saying so, which is the failure this whole path exists to prevent.
     */
    private fun makeRoom(db: PhoneDiaryDatabase) {
        val events = db.events()
        val total = events.count()
        val excess = total - SyncLimits.MAX_EVENTS
        if (excess > 0) {
            // Reserve the row the receipt itself will occupy, so writing it cannot push the
            // queue back over the cap it was just trimmed to.
            val protectedTypes = QueueOverflow.PROTECTED_TYPES.toList()
            val room = excess + 1
            val evictedAt = Instant.now().toString()
            val eventId = UUID.randomUUID().toString()
            val localSeq = allocateLocalSeq(db)
            val evicted = events.deleteOldestExcept(room, protectedTypes)
            if (evicted > 0) {
                writeOverflow(db, eventId, evictedAt, localSeq, evicted, total - evicted)
            }
        }

        // The lane has its own ceiling: a phone that emits a governance event every minute is
        // the same unbounded queue in a different place.
        val protectedTypes = QueueOverflow.PROTECTED_TYPES.toList()
        val protectedCount = events.countOf(protectedTypes)
        if (protectedCount > QueueOverflow.PROTECTED_KEEP) {
            events.deleteOldestOf(protectedCount - QueueOverflow.PROTECTED_KEEP, protectedTypes)
        }
    }

    private fun writeOverflow(
        db: PhoneDiaryDatabase,
        eventId: String,
        observedAt: String,
        localSeq: Long,
        evicted: Int,
        kept: Int,
    ) {
        val signature =
            signer?.sign(
                QueueOverflow.signedText(
                    eventId = eventId,
                    observedAt = observedAt,
                    localSeq = localSeq,
                    evicted = evicted,
                    kept = kept,
                ),
            )
        val summary =
            DeviceEvent(
                eventId = eventId,
                eventType = QueueOverflow.EVENT_TYPE,
                observedAt = observedAt,
                payload =
                    QueueOverflow.payload(
                        eventId = eventId,
                        observedAt = observedAt,
                        localSeq = localSeq,
                        evicted = evicted,
                        kept = kept,
                        signatureBase64 = signature?.second,
                        keyFingerprint = signature?.first,
                    ),
                localSeq = localSeq,
            )
        db.events().insert(summary.toRow())
        Log.w(TAG, "queue overflow: $evicted events evicted, $kept kept")
    }

    /**
     * One counter for the phone's whole life, in the database it belongs to.
     *
     * `MAX(value) + 1` over the queue would restart whenever the queue emptied, and a
     * `local_seq` that repeats is worse than none: it makes a gap and a replay look the same.
     */
    private fun allocateLocalSeq(db: PhoneDiaryDatabase): Long {
        val next = (db.meta().value(LOCAL_SEQ)?.toLongOrNull() ?: 0L) + 1
        db.meta().put(MetaRow(LOCAL_SEQ, next.toString()))
        return next
    }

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

        /** The one monotonic counter this phone allocates `local_seq` from. */
        const val LOCAL_SEQ = "event_local_seq"
    }
}
