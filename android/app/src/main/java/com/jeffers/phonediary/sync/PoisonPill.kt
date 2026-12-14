package com.jeffers.phonediary.sync

import com.jeffers.phonediary.data.ApiError
import com.jeffers.phonediary.data.DeviceEvent

/**
 * Finding the one event that makes the server refuse a whole batch.
 *
 * `rpc_ingest_events_v1` parses the batch it is given with `jsonb_to_recordset`, so a
 * single row whose `event_id` is not a UUID, or whose `observed_at` is not a timestamp,
 * raises for the *whole statement*. The client saw that as `PT400`/HTTP 400, and the sync
 * path answered by marking the device unknown and returning success — a queue that never
 * moved, an alert that blamed the family, and a diary that silently stopped. A row the
 * server can never accept is a poison pill: no amount of retrying will make it valid, and
 * every future batch that contains it fails too.
 *
 * The fix is bisection. When a batch is refused permanently, the device reproduces the
 * refusal on halves until it has either a single offending event or a clean bill of health
 * for every row. The offenders are then dropped with a receipt, and the survivors are
 * re-sent. That is bounded: at most `log2(n)` probes per poisoned batch, and after one
 * pass the queue holds no event the server refuses.
 *
 * The probe answer is three-valued on purpose. A probe that fails *transiently* (429, 5xx,
 * a dropped connection) says nothing about the event's content, and treating it as a
 * rejection would delete a valid event on the strength of a bad minute of network. On
 * [Answer.UNKNOWN] the search stops and nothing is dropped.
 */
internal object PoisonPill {
    /**
     * Ceiling on round trips for one isolation, so a pathological batch cannot turn a
     * sync into hundreds of requests on a prepaid data plan.
     *
     * The search costs about `log2(batch)` probes per bad row, and the batch ceiling is 500,
     * so nine bad rows fit in about ninety. The old ceiling of 32 could not even converge on
     * five (R12-A1-05: a queue with more than four refused rows stalled forever, retrying the
     * same batch every fifteen minutes). Running out is no longer a dead end — whatever the
     * search has already named is set aside, so each pass makes progress — but it should be
     * rare enough that the ceiling is a guard rather than the normal path.
     */
    const val MAX_PROBES = 96

    /** The two refusals that are about the batch's content, not the phone's state. */
    private val contentRefusals: Set<ApiError> =
        setOf(ApiError.VALIDATION_FAILED, ApiError.POLICY_INVALID)

    /** What one probe said about the events it carried. */
    enum class Answer {
        /** The server took every event in the probe. */
        ACCEPTED,

        /** The server refused the probe for a reason another attempt would repeat. */
        REJECTED,

        /** The probe failed for a reason that says nothing about the events. */
        UNKNOWN,
    }

    /**
     * The outcome of one isolation.
     *
     * [accepted] and [rejected] keep the batch's own order, because the caller settles the
     * first and sets the second aside, and neither may be reordered. [halted] means a probe
     * could not give a verdict at all: nothing may be dropped in that case. [exhausted] means
     * the probe budget ran out — a different fact, because a search that named some rows still
     * knows something about them.
     */
    data class Isolation(
        val accepted: List<DeviceEvent>,
        val rejected: List<DeviceEvent>,
        val probes: Int,
        val halted: Boolean,
        val exhausted: Boolean,
    )

    /**
     * What an isolation's verdict means for the queue.
     *
     * The cases are the whole decision, and they are a value rather than an `if` chain so the
     * decision can be pinned by a test: a probe that could not give a verdict must never cost
     * an event, a batch refused only as a whole has no row to blame, and a named row is the one
     * case where something leaves the queue.
     */
    sealed interface Recovery {
        /** [Answer.UNKNOWN] somewhere in the search: nothing may be dropped. */
        data object RetryInconclusive : Recovery

        /** Every event passed alone, so the refusal was about the envelope. */
        data object RetryNoBlame : Recovery

        /** The budget ran out before any row was named: nothing may be dropped. */
        data object RetryUnresolved : Recovery

        /**
         * These rows the server will never accept; the queue is re-sent without them.
         *
         * [partial] means the search stopped at its ceiling after naming some rows, so more
         * may follow on the next pass — the named ones still go, because holding a row the
         * server refuses forever is what stopped the queue moving in the first place.
         */
        data class Quarantine(
            val rejected: List<DeviceEvent>,
            val partial: Boolean,
        ) : Recovery
    }

    /**
     * Whether a refusal is about the content of the batch rather than the state of the
     * phone.
     *
     * `PT400` is the envelope or a row failing to parse, and `PT422` is a row that parsed
     * but was refused; both are answered the same way by a retry, which is never the right
     * answer. Everything else — a rate limit, a lost connection, an expired token — is a
     * different problem with a different response.
     */
    fun isBatchRejection(error: ApiError): Boolean = error in contentRefusals

    /**
     * Bisects [batch] until every event is either accepted alone or known to be refused.
     *
     * @param probe sends one sub-batch and classifies the answer
     */
    fun isolate(
        batch: List<DeviceEvent>,
        maxProbes: Int = MAX_PROBES,
        probe: (List<DeviceEvent>) -> Answer,
    ): Isolation {
        val accepted = mutableListOf<DeviceEvent>()
        val rejected = mutableListOf<DeviceEvent>()
        var remaining = maxProbes
        var halted = false
        var exhausted = false

        fun walk(part: List<DeviceEvent>) {
            if (halted || part.isEmpty()) return
            if (remaining <= 0) {
                exhausted = true
                return
            }
            remaining -= 1
            when (probe(part)) {
                Answer.ACCEPTED -> accepted += part
                Answer.UNKNOWN -> halted = true
                Answer.REJECTED ->
                    if (part.size == 1) {
                        rejected += part
                    } else {
                        val middle = part.size / 2
                        walk(part.subList(0, middle))
                        walk(part.subList(middle, part.size))
                    }
            }
        }

        walk(batch)

        val position = batch.withIndex().associate { (index, event) -> event.eventId to index }

        fun inOrder(events: List<DeviceEvent>): List<DeviceEvent> {
            val ordered = events.sortedBy { event -> position[event.eventId] ?: Int.MAX_VALUE }
            return ordered
        }

        return Isolation(
            accepted = inOrder(accepted),
            rejected = inOrder(rejected),
            probes = maxProbes - remaining,
            halted = halted,
            exhausted = exhausted,
        )
    }

    /** The read of an [Isolation] that decides what [isolateAndRecover] does next. */
    fun recoveryFor(isolation: Isolation): Recovery {
        val verdict =
            when {
                // A probe with no verdict is not evidence about any row, whatever else the
                // search found: nothing may leave the queue on the strength of a bad minute.
                isolation.halted -> Recovery.RetryInconclusive
                isolation.rejected.isEmpty() && isolation.exhausted -> Recovery.RetryUnresolved
                isolation.rejected.isEmpty() -> Recovery.RetryNoBlame
                // Named rows go even when the search stopped early, because keeping one the
                // server will never accept is what stops the whole queue moving.
                else -> Recovery.Quarantine(isolation.rejected, partial = isolation.exhausted)
            }
        return verdict
    }
}
