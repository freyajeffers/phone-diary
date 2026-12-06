package com.jeffers.phonediary.sync

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * What one upload's answer says about the batch.
 *
 * [accepted], [rejected] and [blocked] are the server's own counts, kept for the log;
 * [removable] is how many leading queued events may leave the queue.
 */
internal data class BatchSettlement(
    val accepted: Int,
    val rejected: Int?,
    val blocked: Int?,
    val removable: Int,
)

/**
 * How far the queued events may advance after one upload.
 *
 * The queue used to advance only when the server accepted *every* event in the envelope
 * (`accepted == pending.size`), and `rpc_ingest_events_v1` almost never reports a batch
 * that way: `accepted` counts only the rows that were really inserted, while a replay
 * (`on conflict … do nothing`), an event the parent blocked, and a malformed or too-old
 * event are all counted as `rejected` or `blocked`. One such event anywhere in a batch
 * therefore pinned the whole queue — every pass re-sent the same events, the server
 * discarded the duplicates, and the phone never moved on. The diary stopped recording and
 * the only symptom was a queue that stayed full.
 *
 * The rule here follows the server's own accounting. `accepted + rejected + blocked` is
 * every event in the batch with a final answer: stored, or discarded for good. Only those
 * may leave the queue, and when the whole batch has an answer the whole batch leaves it —
 * which is also what makes the documented crash case ("app killed after 200 OK, before
 * queue trim") recover: the re-sent events come back as replays and are settled.
 *
 * A server that does not report `rejected` predates that column, and a shortfall there
 * cannot be told apart from "not processed", so only what it explicitly accepted is
 * dropped. That is the older, stalling behaviour, kept deliberately for that one case.
 */
internal object QueueAdvance {
    /**
     * Reads one upload's answer out of an `rpc_sync_v1` response and decides the advance.
     *
     * A missing count is null, never zero: a server that reports `rejected: 0` is saying
     * nothing was discarded, while one that omits the key cannot say so, and the two must
     * not be confused.
     */
    fun settled(
        queued: Int,
        sent: Int,
        response: JsonObject?,
    ): BatchSettlement {
        val events = response?.get("events") as? JsonObject
        val accepted = events?.intAt("accepted") ?: 0
        val rejected = events?.intAt("rejected")
        val blocked = events?.intAt("blocked")
        return BatchSettlement(
            accepted = accepted,
            rejected = rejected,
            blocked = blocked,
            removable = advanceBy(queued, sent, accepted, rejected, blocked),
        )
    }

    /**
     * @param queued events taken from `EventStore`, in upload order
     * @param sent events placed in the envelope: [queued] plus any sample held only in
     *   memory, which was never in the store and so cannot be removed from it
     * @param accepted rows the server inserted
     * @param rejected rows the server will never store (malformed, too old, or a replay it
     *   already has), or null when the server does not report them
     * @param blocked rows the server dropped because a parent blocked that app
     * @return how many of the leading [queued] events may be removed
     */
    fun advanceBy(
        queued: Int,
        sent: Int,
        accepted: Int,
        rejected: Int?,
        blocked: Int?,
    ): Int {
        if (queued <= 0 || sent <= 0) return 0
        // Only events that were actually sent can have an answer, and only events that came
        // from the store can be removed from it.
        val fromStore = queued.coerceAtMost(sent)
        val inserted = accepted.coerceAtLeast(0)
        val settled =
            rejected?.let { discarded ->
                inserted + discarded.coerceAtLeast(0) + (blocked ?: 0).coerceAtLeast(0)
            }
        val drop = if (settled != null && settled >= sent) fromStore else inserted
        return drop.coerceIn(0, fromStore)
    }
}

/** One count out of a per-collection result, or null when the server did not send it. */
private fun JsonObject.intAt(key: String): Int? =
    this[key]
        ?.jsonPrimitive
        ?.contentOrNull
        ?.toIntOrNull()
