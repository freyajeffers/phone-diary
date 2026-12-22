package com.jeffers.phonediary.sync

import android.util.Log
import androidx.work.ListenableWorker
import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.SyncEnvelope
import java.util.UUID

/**
 * Finds the events the server refuses, sets them aside, and tries the queue once more.
 *
 * The probes are ordinary syncs of a subset, so every accepted probe is also real work:
 * those events are stored now and are settled out of the queue rather than queued again for
 * the next pass to re-send (R12-A1-05). Rows the search names are quarantined, which writes a
 * signed receipt and keeps the row on the phone instead of deleting it. Nothing leaves the
 * queue on an inconclusive answer, because a rate limit or a lost connection says nothing
 * about the row that happened to be in the probe.
 */
internal suspend fun isolateAndRecover(
    api: PhoneDiaryApi,
    events: EventStore,
    stored: List<DeviceEvent>,
    rerun: suspend () -> ListenableWorker.Result,
): ListenableWorker.Result {
    val isolation =
        PoisonPill.isolate(stored) { part ->
            probeBatch(api, part)
        }

    // The probes are real syncs, so whatever they carried is on the server already. That is
    // true of every answer, not only of the one that quarantines: leaving accepted rows
    // queued on an inconclusive or unblamed pass means the next pass re-sends what the
    // server has and the queue never shrinks. Settling here is the difference between a
    // search that makes progress and one that only re-orders.
    val settled = events.settle(isolation.accepted.map { event -> event.eventId })

    return when (val recovery = PoisonPill.recoveryFor(isolation)) {
        PoisonPill.Recovery.RetryInconclusive -> {
            Log.w(
                "PD_SYNC",
                "a batch of ${stored.size} was refused; isolation stopped after " +
                    "${isolation.probes} probes without a verdict, so nothing was dropped " +
                    "(settled $settled uploaded)",
            )
            SyncWorker.recordResult("batch refused; isolation inconclusive after ${isolation.probes} probes")
            ListenableWorker.Result.retry()
        }
        PoisonPill.Recovery.RetryUnresolved -> {
            Log.w(
                "PD_SYNC",
                "a batch of ${stored.size} was refused; the search stopped at its ceiling " +
                    "(${isolation.probes} probes) before naming any row, so nothing was dropped",
            )
            SyncWorker.recordResult("batch refused; isolation ran out of probes after ${isolation.probes}")
            ListenableWorker.Result.retry()
        }
        PoisonPill.Recovery.RetryNoBlame -> {
            // Every row is acceptable on its own, so the refusal is about the envelope —
            // size, shape, or something the next pass will see differently. Dropping data
            // would be guessing.
            Log.w(
                "PD_SYNC",
                "a batch of ${stored.size} was refused but every event passed alone; " +
                    "not dropping any (${isolation.probes} probes, settled $settled uploaded)",
            )
            SyncWorker.recordResult("batch refused, no single event to blame")
            ListenableWorker.Result.retry()
        }
        is PoisonPill.Recovery.Quarantine -> {
            // The accepted rows are already settled above; the named ones go to the shelf
            // with a receipt, and are never deleted.
            val quarantined = events.quarantine(recovery.rejected)
            Log.w(
                "PD_SYNC",
                "set aside $quarantined event(s) the server will never accept " +
                    "(${recovery.rejected.map { it.eventType }}); settled $settled accepted, " +
                    "${isolation.probes} probes${if (recovery.partial) ", search incomplete" else ""}",
            )
            SyncWorker.recordResult(
                "set aside $quarantined unacceptable event(s) after ${isolation.probes} probes" +
                    if (recovery.partial) " (search incomplete)" else "",
            )

            // The queue is shorter and now holds only events the server can take, so the pass
            // that follows is the one that should always have worked.
            rerun()
        }
    }
}

/** One isolation probe: a sync carrying only these events. */
@Suppress("TooGenericExceptionCaught") // a probe's failure is "no verdict", not a crash
private fun probeBatch(
    api: PhoneDiaryApi,
    part: List<DeviceEvent>,
): PoisonPill.Answer =
    try {
        api.sync(SyncEnvelope(cycleId = UUID.randomUUID().toString(), events = part))
        PoisonPill.Answer.ACCEPTED
    } catch (e: ApiException) {
        if (PoisonPill.isBatchRejection(e.error)) PoisonPill.Answer.REJECTED else PoisonPill.Answer.UNKNOWN
    } catch (e: Exception) {
        // A dropped connection mid-probe is not a verdict about the events.
        Log.i("PD_SYNC", "probe of ${part.size} event(s) passed no verdict: ${e.message}")
        PoisonPill.Answer.UNKNOWN
    }
