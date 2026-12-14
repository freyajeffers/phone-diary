package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The one event that exists because something was lost.
 *
 * The queue is capped at the server's per-batch limit, and a phone that collects for a week
 * without a network fills it. It used to make room by deleting the oldest row and saying
 * nothing, so a flood of chat notifications could evict the record of a limit being reached
 * and the diary would show a quiet week instead of a week that was truncated (R6-01).
 *
 * Two rules replace that:
 *
 *  1. **A reserved lane.** The types in [PROTECTED_TYPES] are never evicted to make room for
 *     collection. They are the events a parent reads to answer "did the phone do what it was
 *     told", and they are rare, so keeping them costs nothing.
 *  2. **A receipt for the loss.** When anything else is evicted, one [EVENT_TYPE] summary is
 *     written *before* the trim, carrying the exact number of rows that went with it. The
 *     count is the point: "9,120 events were dropped" is a fact a parent can act on, and
 *     "your diary has gaps" is not.
 *
 * The summary is signed with this phone's own key, over a domain-separated message, so the
 * count is attributable to the device that lost the rows rather than to whoever wrote the
 * row last. The server cannot verify Ed25519 in Postgres today, so the signature is stored
 * for the offline verifier (`W12-02E`) and the phone's own key ring: a signature nobody
 * checks yet is still the difference between evidence and an assertion the moment somebody
 * can.
 */
object QueueOverflow {
    /** The wire type of the summary event. */
    const val EVENT_TYPE = "QUEUE_OVERFLOW"

    /** Domain separation for the signature: this message is never a policy or a command. */
    const val DOMAIN = "PD_QUEUE_OVERFLOW_V1"

    /**
     * Types the queue may never evict to make room for collection.
     *
     * A closed list, deliberately: a security event that is not named here is evictable, so
     * adding one of those to the queue means adding it here in the same change. The names
     * are the governance and tamper vocabulary this build can already produce or is about to
     * (`EMERGENCY_STOP_COLLECTION` arrives with `R9-SM-01`, the `ADMIN_*` receipts with
     * `W08-01A`), plus the summary itself — a second flood must not erase the record of the
     * first.
     */
    val PROTECTED_TYPES: Set<String> =
        setOf(
            EVENT_TYPE,
            QueueQuarantine.EVENT_TYPE,
            "LIMIT_REACHED",
            "EMERGENCY_STOP_COLLECTION",
            "BREAKGLASS_REDEEMED",
            "ADMIN_ACTIVATED",
            "ADMIN_DEACTIVATE_REQUESTED",
            "ADMIN_DEACTIVATED",
        )

    /**
     * How many protected rows survive when the reserved lane alone is over its own cap.
     *
     * The lane has a ceiling as well, because "never evict" plus a phone that emits a limit
     * event every minute is the same unbounded queue in a different place. A hundred is far
     * more than a week of governance events and far below the batch cap, so this only bites
     * on a pathological device.
     */
    const val PROTECTED_KEEP = 100

    /** The exact bytes the signature covers: the domain tag, then the canonical summary. */
    fun signedText(
        eventId: String,
        observedAt: String,
        localSeq: Long,
        evicted: Int,
        kept: Int,
    ): ByteArray = "$DOMAIN\u0000${canonical(eventId, observedAt, localSeq, evicted, kept)}".toByteArray()

    /**
     * The summary's payload.
     *
     * `evicted` is what was actually deleted — read back from the delete, never the number
     * the trim was asked for — and `kept` is what the queue held afterwards, so a reader can
     * tell "the phone is at its cap" from "the phone lost a day".
     */
    fun payload(
        eventId: String,
        observedAt: String,
        localSeq: Long,
        evicted: Int,
        kept: Int,
        signatureBase64: String? = null,
        keyFingerprint: String? = null,
    ): JsonObject =
        buildJsonObject {
            put("evicted", evicted)
            put("kept", kept)
            put("local_seq", localSeq)
            put("observed_at", observedAt)
            // Kept in the payload as well, so the signature can be checked against exactly
            // the values a reader is looking at rather than against fields the server may
            // have re-ordered or re-typed.
            put("signed_event_id", eventId)
            if (signatureBase64 != null) put("signature", signatureBase64)
            if (keyFingerprint != null) put("key_fingerprint", keyFingerprint)
        }

    /** Whether this type may be evicted to make room. */
    fun evictable(eventType: String): Boolean = eventType !in PROTECTED_TYPES

    /**
     * The message, in one shape, so the bytes that were signed and the bytes a verifier
     * rebuilds cannot drift.
     *
     * Field order is fixed here rather than inherited from a serializer: two runtimes that
     * insert keys in different orders produce two different signatures for the same fact,
     * which is the one failure a signature can never explain.
     */
    private fun canonical(
        eventId: String,
        observedAt: String,
        localSeq: Long,
        evicted: Int,
        kept: Int,
    ): String =
        buildString {
            append("{\"evicted\":").append(evicted)
            append(",\"event_id\":\"").append(eventId).append('"')
            append(",\"kept\":").append(kept)
            append(",\"local_seq\":").append(localSeq)
            append(",\"observed_at\":\"").append(observedAt).append('"')
            append('}')
        }
}
