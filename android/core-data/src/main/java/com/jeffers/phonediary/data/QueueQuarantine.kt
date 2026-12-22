package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * The one event that exists because the queue gave up on a row.
 *
 * [QueueOverflow] is about volume: a full queue makes room. This is about content: a row the
 * server refuses every time (`PT400`, `PT422`) blocks every batch behind it, so it cannot stay
 * where it is. Deleting it silently was the old behaviour, and it was the worst of the three
 * options — the diary lost a row and said nothing, so a parent saw a gap where a limit had
 * been reached and no one could tell a lost event from an event that never happened
 * (R12-A1-05).
 *
 * Two things happen instead, and both are on purpose:
 *
 *  1. **The row is kept.** It moves to the phone's bounded dead-letter table, so what the
 *     server refused is still on the child's own device — the phone is the system of record
 *     for its history — and a person with the phone can see what it was.
 *  2. **The queue carries a receipt.** One [EVENT_TYPE] summary is written *before* the row
 *     leaves the queue, naming how many rows went, of which kinds, and a digest over all of
 *     them. That summary is an ordinary event: it syncs, a parent can read it, and a gap in
 *     the diary now has a line in it.
 *
 * The summary is signed with this phone's own key over a domain-separated message, exactly as
 * the overflow receipt is, so the count is attributable to the device that lost the rows. The
 * server cannot verify Ed25519 in Postgres yet; the signature is stored for the offline
 * verifier and the phone's own key ring, because a signature nobody checks yet is still the
 * difference between evidence and an assertion the moment somebody can.
 */
object QueueQuarantine {
    /** The wire type of the summary event. */
    const val EVENT_TYPE = "QUEUE_QUARANTINED"

    /** Domain separation for the signature: this message is never a policy or a command. */
    const val DOMAIN = "PD_QUEUE_QUARANTINED_V1"

    /**
     * How many dead letters the phone keeps.
     *
     * Two hundred is several months of anything the server refuses at this scale — a poison
     * row is a defect, not a pattern — and small enough that the table can never become the
     * thing that fills the disk on a phone whose diary is supposed to keep recording.
     */
    const val MAX_LETTERS = 200

    /**
     * How many event ids the receipt names.
     *
     * The count is exact and the digest covers every row, so the naming is a convenience
     * rather than the evidence: a batch can carry five hundred rows and a payload five
     * hundred ids long would be a receipt nobody wants to store.
     */
    const val MAX_NAMED = 20

    /**
     * Types that are quarantined but marked as security events rather than discarded.
     *
     * The queue's reserved lane already protects these from *eviction*; a poison pill is the
     * other way to lose one, so the dead-letter row carries the flag and a reader can tell
     * that the receipt is about the record of a limit or a break-glass redemption rather than
     * about a notification.
     */
    val PROTECTED_TYPES: Set<String> = QueueOverflow.PROTECTED_TYPES + EVENT_TYPE

    /** A quarantined row, as the receipt and the dead-letter table both describe it. */
    data class Letter(
        val eventId: String,
        val eventType: String,
        val observedAt: String,
        val localSeq: Long?,
        val security: Boolean,
    )

    /**
     * Whether a pass that set [letters] aside should write a receipt about them.
     *
     * A receipt is itself a queued event, and the server can refuse it too. Answering
     * "always yes" makes that a loop: the refused receipt is quarantined, which writes
     * another receipt, which is refused. Answering "no" for a receipt-only pass is the
     * other half of the pair with [PROTECTED_TYPES]: the row still moves to the
     * dead-letter shelf (it is never deleted), the shelf keeps its payload, and the queue
     * stops carrying a summary nobody can read. A mixed pass is summarised in full,
     * receipt included, because the digest is only evidence if it covers every row.
     */
    fun summarises(letters: List<Letter>): Boolean = letters.any { letter -> letter.eventType != EVENT_TYPE }

    /**
     * The queue's quarantine state, as `meta` stores it.
     *
     * [state] is one of [HEALTHY] or [QUARANTINED]; [streak] counts consecutive passes
     * that set rows aside since the queue last moved a batch successfully, which is what
     * tells "one bad row" from "the server is refusing everything". [letters] is read from
     * the dead-letter shelf rather than stored, so it cannot drift from the table.
     */
    data class Health(
        val state: String = HEALTHY,
        val streak: Int = 0,
        val lastQuarantinedAt: Long = 0L,
        val lastReceipt: String = "",
        val letters: Int = 0,
    ) {
        val quarantined: Boolean get() = state == QUARANTINED
    }

    /** No row is waiting to be re-sent after a refusal. */
    const val HEALTHY = "HEALTHY"

    /** At least one row was set aside and the queue has not moved a batch since. */
    const val QUARANTINED = "QUARANTINED"

    const val STATE_KEY = "queue_state"
    const val STREAK_KEY = "queue_quarantine_streak"
    const val AT_KEY = "queue_quarantined_at"
    const val RECEIPT_KEY = "queue_quarantine_receipt"

    /**
     * The transition one pass makes when it set [removed] rows aside.
     *
     * A pass that removed nothing changes nothing: the second isolation of the same rows
     * finds them already on the shelf, and re-writing the state would turn a crash-recovery
     * re-run into a second "quarantine happened" event. [receiptId] is null when the pass
     * wrote no receipt (a receipt-only pass), and the previous one is kept rather than
     * erased.
     */
    fun afterQuarantine(
        previous: Health,
        removed: Int,
        now: Long,
        receiptId: String?,
    ): Health =
        if (removed <= 0) {
            previous
        } else {
            previous.copy(
                state = QUARANTINED,
                streak = previous.streak + 1,
                lastQuarantinedAt = now,
                lastReceipt = receiptId ?: previous.lastReceipt,
            )
        }

    /**
     * The transition a completed sync makes.
     *
     * The queue moving is the exit condition: a batch the server settled means the rows
     * that were refused are no longer in front of the queue, so the streak restarts and
     * the state reads healthy again. The letters on the shelf stay — evidence does not
     * expire because the queue recovered.
     */
    fun afterSettled(previous: Health): Health = previous.copy(state = HEALTHY, streak = 0)

    fun letters(events: List<DeviceEvent>): List<Letter> =
        events.map { event ->
            Letter(
                eventId = event.eventId,
                eventType = event.eventType,
                observedAt = event.observedAt,
                localSeq = event.localSeq,
                security = event.eventType in PROTECTED_TYPES,
            )
        }

    /**
     * The digest over every quarantined row, in queue order.
     *
     * `event_id|event_type` per row, newline-separated: two rows with the same id are the same
     * row, so the pair is enough to name the set without carrying the content.
     */
    fun digest(letters: List<Letter>): String {
        val text =
            letters.joinToString(separator = "\n") { letter -> "${letter.eventId}|${letter.eventType}" }
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return hash.joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    /** The exact bytes the signature covers: the domain tag, then the canonical summary. */
    fun signedText(
        eventId: String,
        observedAt: String,
        localSeq: Long,
        letters: List<Letter>,
        kept: Int,
    ): ByteArray {
        val message = "$DOMAIN\u0000${canonical(eventId, observedAt, localSeq, letters, kept)}"
        return message.toByteArray(Charsets.UTF_8)
    }

    /**
     * The summary's payload.
     *
     * `count` is what actually left the queue — read back from the delete, never the number
     * the caller asked for — and `kept` is what the queue holds afterwards, so a reader can
     * tell "one bad row" from "the queue is refusing everything".
     */
    fun payload(
        eventId: String,
        observedAt: String,
        localSeq: Long,
        letters: List<Letter>,
        kept: Int,
        signatureBase64: String? = null,
        keyFingerprint: String? = null,
    ): JsonObject =
        buildJsonObject {
            // Two locals rather than two long chains: a chain of four calls has to be broken
            // across lines, and a statement broken across lines reads worse than a name.
            val kinds = letters.map { letter -> letter.eventType }.distinct().sorted()
            val named = letters.take(MAX_NAMED).map { letter -> letter.eventId }
            put("count", letters.size)
            put("kept", kept)
            put("local_seq", localSeq)
            put("observed_at", observedAt)
            put("event_ids", named.joinToString(","))
            put("event_types", kinds.joinToString(","))
            put("security_events", letters.count { letter -> letter.security })
            put("digest", digest(letters))
            // Kept in the payload as well, so the signature can be checked against exactly the
            // values a reader is looking at rather than against fields the server may have
            // re-ordered or re-typed.
            put("signed_event_id", eventId)
            if (signatureBase64 != null) put("signature", signatureBase64)
            if (keyFingerprint != null) put("key_fingerprint", keyFingerprint)
        }

    /** The sentence the queue writes to the log and the receipt uses nowhere else. */
    fun summary(count: Int): String = if (count == 1) "1 event" else "$count events"

    /**
     * The message, in one shape, so the bytes that were signed and the bytes a verifier
     * rebuilds cannot drift. Field order is fixed here rather than inherited from a serializer
     * for the same reason [QueueOverflow] fixes it: two runtimes that insert keys in different
     * orders produce two different signatures for the same fact.
     */
    private fun canonical(
        eventId: String,
        observedAt: String,
        localSeq: Long,
        letters: List<Letter>,
        kept: Int,
    ): String =
        buildString {
            append("{\"count\":").append(letters.size)
            append(",\"digest\":\"").append(digest(letters)).append('"')
            append(",\"event_id\":\"").append(eventId).append('"')
            val types = letters.map { letter -> letter.eventType }.distinct().sorted()
            append(",\"event_types\":\"").append(types.joinToString(",")).append('"')
            append(",\"kept\":").append(kept)
            append(",\"local_seq\":").append(localSeq?.toString() ?: "null")
            append(",\"observed_at\":\"").append(observedAt).append('"')
            append('}')
        }
}
