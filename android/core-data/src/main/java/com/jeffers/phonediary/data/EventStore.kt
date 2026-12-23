package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.db.DeadLetterRow
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.DiaryWrites
import com.jeffers.phonediary.db.MetaRow
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import com.jeffers.phonediary.db.contentHash
import com.jeffers.phonediary.db.encoded
import com.jeffers.phonediary.db.notificationKey
import com.jeffers.phonediary.db.toEvent
import com.jeffers.phonediary.db.toRow
import com.jeffers.phonediary.security.Sha256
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
    /**
     * Where the capture-time monotonic reading comes from (R6-07). Null in a test that has no
     * device clock, so the stamp appears on the phone and never is invented by a test.
     */
    private val monotonic: (() -> MonotonicReading)? = null,
) {
    /** Production: the app-wide encrypted store, opened on first use. */
    constructor(context: Context) : this(
        null,
        context.applicationContext,
        DeviceOverflowSigner(context.applicationContext),
        { MonotonicStamp.fromContext(context.applicationContext) },
    )

    /** Tests and callers that already hold the store. */
    constructor(database: PhoneDiaryDatabase) : this(database, null, null)

    /** A test that supplies a fixed monotonic reading. */
    constructor(database: PhoneDiaryDatabase, monotonic: () -> MonotonicReading) : this(
        database,
        null,
        null,
        monotonic,
    )

    private fun stamp(event: DeviceEvent): DeviceEvent {
        val reading = monotonic ?: return event
        return MonotonicStamp.attach(event, reading())
    }

    fun append(event: DeviceEvent) {
        runCatching {
            val db = requireDatabase()
            db.runInTransaction {
                // Stamped before it is stored, so what the queue holds and what the wire
                // carries are the same number — a batch that had to renumber would prove
                // nothing about the order the phone recorded things in.
                val stamped = stamp(event).copy(localSeq = allocateLocalSeq(db))
                DiaryWrites.append(db, stamped.toRow())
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
     *
     * Once the child has consented to `notification_text`, replacing the row would delete
     * words they agreed to share, so the queue keeps one row per distinct message instead
     * (R6-05). The rule itself lives in [ThreadAppend], which is pure and asserted on the
     * JVM; this function is only the transaction that applies it.
     */
    fun appendOrReplace(
        notificationKey: String,
        event: DeviceEvent,
    ) {
        val changed =
            runCatching {
                val db = requireDatabase()
                var wrote = false
                db.runInTransaction {
                    val threads = db.threads()
                    val rows = threads.rowsForKey(notificationKey)
                    val stamped = stamp(event)
                    val plan =
                        ThreadAppend.plan(
                            existingHashes = rows.map { it.contentHash },
                            freshHash = stamped.contentHash(),
                            textConsented = CollectionGate.allows("notification_text"),
                        )
                    when (plan.action) {
                        ThreadAppend.Action.UNCHANGED -> Unit
                        ThreadAppend.Action.REPLACE_OLDEST -> {
                            val existing = rows.first()
                            DiaryWrites.replaceContent(
                                db,
                                existing.seq,
                                stamped.eventType,
                                stamped.contentHash(),
                                stamped.encoded,
                            )
                            wrote = true
                        }
                        ThreadAppend.Action.APPEND -> {
                            DiaryWrites.append(db, stamped.copy(localSeq = allocateLocalSeq(db)).toRow())
                            if (plan.evict > 0) threads.deleteOldestForKey(notificationKey, plan.evict)
                            makeRoom(db)
                            wrote = true
                        }
                    }
                }
                wrote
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
        val protectedTypes = QueueOverflow.PROTECTED_TYPES.toList()
        val total = events.count()
        val excess = total - SyncLimits.MAX_EVENTS
        if (excess > 0) {
            // Reserve the row the receipt itself will occupy, so writing it cannot push the
            // queue back over the cap it was just trimmed to.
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
        events.trimProtected(QueueOverflow.PROTECTED_KEEP, protectedTypes)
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
        DiaryWrites.append(db, summary.toRow())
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
     * Sets aside events the server will never accept, and says so on the queue and on the
     * phone's own receipt.
     *
     * A dropped event is the one loss the queue cannot hide. Two records are written instead of
     * a silent delete (R12-A1-05): the row moves to the bounded `dead_letters` shelf, so what
     * the server refused is still on the child's own device, and a signed [QueueQuarantine]
     * summary enters the queue, so the gap has a line in it and a parent can read what
     * happened. The summary is written *before* the rows leave, because a crash between the two
     * would otherwise leave rows deleted with nothing to show for them — the exact failure this
     * path exists to prevent.
     *
     * @return how many rows were actually removed
     */
    fun quarantine(events: List<DeviceEvent>): Int {
        if (events.isEmpty()) return 0
        val letters = QueueQuarantine.letters(events)
        // A receipt is a queue event like any other, and the server can refuse it. When the
        // only thing being set aside is a receipt, writing another one is how the queue ends
        // up summarising its own summaries for ever; the rows still move to the shelf.
        val summarise = QueueQuarantine.summarises(letters)
        var receiptId: String? = null
        val removed =
            runCatching {
                val db = requireDatabase()
                var deleted = 0
                db.runInTransaction {
                    val before = db.events().count()
                    val lettersDao = db.deadLetters()
                    val quarantinedAt = System.currentTimeMillis()
                    events.forEach { event ->
                        lettersDao.insert(
                            DeadLetterRow(
                                eventId = event.eventId,
                                eventType = event.eventType,
                                observedAt = event.observedAt,
                                localSeq = event.localSeq,
                                quarantinedAt = quarantinedAt,
                                security = if (event.eventType in QueueQuarantine.PROTECTED_TYPES) 1 else 0,
                                payload = event.encoded,
                                payloadSha256 = Sha256.hex(event.encoded),
                            ),
                        )
                    }
                    lettersDao.trim(QueueQuarantine.MAX_LETTERS)
                    // The delete decides whether this pass wrote anything at all. A row the
                    // shelf already holds is removed zero times, and a receipt for that
                    // would be a summary of nothing -- written again on every re-isolation.
                    deleted = db.events().deleteByEventIds(events.map { it.eventId })
                    if (summarise && deleted > 0) {
                        val id = UUID.randomUUID().toString()
                        receiptId = id
                        writeQuarantine(
                            db = db,
                            eventId = id,
                            observedAt = Instant.now().toString(),
                            localSeq = allocateLocalSeq(db),
                            letters = letters,
                            kept = (before - letters.size).coerceAtLeast(0),
                        )
                    }
                    recordQuarantineHealth(db, deleted, receiptId)
                }
                deleted
            }.getOrDefault(0)
        if (removed > 0) recordQuarantineReceipt(letters)
        return removed
    }

    /**
     * The queue's quarantine state, read from `meta` and the dead-letter shelf.
     *
     * The shelf's count is queried rather than stored with the state, so a row that a trim
     * removed can never be reported as still waiting.
     */
    fun quarantineHealth(): QueueQuarantine.Health =
        runCatching {
            val db = requireDatabase()
            readHealth(db).copy(letters = db.deadLetters().count())
        }.getOrDefault(QueueQuarantine.Health())

    /**
     * Records that the queue moved a batch the server settled.
     *
     * Called only after an upload came back, so a passing network blip cannot clear the
     * state that exists to say the queue was stuck.
     */
    fun settled() {
        runCatching {
            val db = requireDatabase()
            writeHealth(db, QueueQuarantine.afterSettled(readHealth(db)))
        }
    }

    private fun recordQuarantineHealth(
        db: PhoneDiaryDatabase,
        removed: Int,
        receiptId: String?,
    ) {
        val next =
            QueueQuarantine.afterQuarantine(
                previous = readHealth(db),
                removed = removed,
                now = System.currentTimeMillis(),
                receiptId = receiptId,
            )
        writeHealth(db, next)
    }

    private fun readHealth(db: PhoneDiaryDatabase): QueueQuarantine.Health {
        val meta = db.meta()
        return QueueQuarantine.Health(
            state = meta.value(QueueQuarantine.STATE_KEY) ?: QueueQuarantine.HEALTHY,
            streak = meta.value(QueueQuarantine.STREAK_KEY)?.toIntOrNull() ?: 0,
            lastQuarantinedAt = meta.value(QueueQuarantine.AT_KEY)?.toLongOrNull() ?: 0L,
            lastReceipt = meta.value(QueueQuarantine.RECEIPT_KEY).orEmpty(),
        )
    }

    private fun writeHealth(
        db: PhoneDiaryDatabase,
        health: QueueQuarantine.Health,
    ) {
        val meta = db.meta()
        meta.put(MetaRow(QueueQuarantine.STATE_KEY, health.state))
        meta.put(MetaRow(QueueQuarantine.STREAK_KEY, health.streak.toString()))
        meta.put(MetaRow(QueueQuarantine.AT_KEY, health.lastQuarantinedAt.toString()))
        // Only when there is one: a receipt-only pass keeps the last receipt id it had,
        // and an empty value must not erase the pointer to a receipt still in the queue.
        if (health.lastReceipt.isNotEmpty()) {
            meta.put(MetaRow(QueueQuarantine.RECEIPT_KEY, health.lastReceipt))
        }
    }

    /**
     * Removes events a probe already uploaded to the server.
     *
     * The poison-pill search is made of real syncs, so half the batch may be stored by the time
     * the culprit is found. Leaving those rows queued means the next pass re-sends what the
     * server already has; settling them here is what makes each search pass shrink the queue
     * instead of merely reordering it (R12-A1-05).
     *
     * @return how many rows went
     */
    fun settle(eventIds: List<String>): Int {
        if (eventIds.isEmpty()) return 0
        return runCatching { requireDatabase().events().deleteByEventIds(eventIds) }.getOrDefault(0)
    }

    private fun writeQuarantine(
        db: PhoneDiaryDatabase,
        eventId: String,
        observedAt: String,
        localSeq: Long,
        letters: List<QueueQuarantine.Letter>,
        kept: Int,
    ) {
        val signature =
            signer?.sign(
                QueueQuarantine.signedText(
                    eventId = eventId,
                    observedAt = observedAt,
                    localSeq = localSeq,
                    letters = letters,
                    kept = kept,
                ),
            )
        val summary =
            DeviceEvent(
                eventId = eventId,
                eventType = QueueQuarantine.EVENT_TYPE,
                observedAt = observedAt,
                payload =
                    QueueQuarantine.payload(
                        eventId = eventId,
                        observedAt = observedAt,
                        localSeq = localSeq,
                        letters = letters,
                        kept = kept,
                        signatureBase64 = signature?.second,
                        keyFingerprint = signature?.first,
                    ),
                localSeq = localSeq,
            )
        DiaryWrites.append(db, summary.toRow())
        Log.w(TAG, "queue quarantine: ${letters.size} event(s) set aside, $kept kept")
    }

    private fun recordQuarantineReceipt(letters: List<QueueQuarantine.Letter>) {
        val context = appContext ?: return
        runCatching {
            val log = CaptureLog.forContext(context)
            // The type says what happened; the label is the same content-free app or category
            // every other receipt carries.
            letters.forEach { letter ->
                log.record(
                    QueueQuarantine.EVENT_TYPE,
                    if (letter.security) letter.eventType else letter.eventType.lowercase(),
                )
            }
        }
    }

    /**
     * Empties the queue and the shelf of what the server refused.
     *
     * Both go together: a dead letter is evidence about *this* identity's history, and a
     * re-pair starts a new one.
     */
    fun clear() {
        runCatching {
            requireDatabase().runInTransaction {
                requireDatabase().deadLetters().clear()
                requireDatabase().events().clear()
            }
        }
    }

    private fun requireDatabase(): PhoneDiaryDatabase =
        database ?: DiaryDatabase.get(checkNotNull(appContext) { "EventStore has neither a store nor a context" })

    private companion object {
        const val TAG = "PD_EVENTS"

        /** The one monotonic counter this phone allocates `local_seq` from. */
        const val LOCAL_SEQ = "event_local_seq"
    }
}
