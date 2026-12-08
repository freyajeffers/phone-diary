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
 * Finds the events the server refuses, drops them, and tries the queue once more.
 *
 * The probes are ordinary syncs of a subset, so every accepted probe is also real work:
 * those events are stored now and will be settled as replays by the pass this function
 * triggers. Nothing is dropped on an inconclusive answer, because a rate limit or a lost
 * connection says nothing about the row that happened to be in the probe.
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

    return when (val recovery = PoisonPill.recoveryFor(isolation)) {
        PoisonPill.Recovery.RetryInconclusive -> {
            Log.w(
                "PD_SYNC",
                "a batch of ${stored.size} was refused; isolation stopped after " +
                    "${isolation.probes} probes without a verdict, so nothing was dropped",
            )
            SyncWorker.recordResult("batch refused; isolation inconclusive after ${isolation.probes} probes")
            ListenableWorker.Result.retry()
        }
        PoisonPill.Recovery.RetryNoBlame -> {
            // Every row is acceptable on its own, so the refusal is about the envelope —
            // size, shape, or something the next pass will see differently. Dropping data
            // would be guessing.
            Log.w(
                "PD_SYNC",
                "a batch of ${stored.size} was refused but every event passed alone; " +
                    "not dropping any (${isolation.probes} probes)",
            )
            SyncWorker.recordResult("batch refused, no single event to blame")
            ListenableWorker.Result.retry()
        }
        is PoisonPill.Recovery.Quarantine -> {
            val dropped = events.quarantine(recovery.rejected)
            Log.w(
                "PD_SYNC",
                "dropped $dropped event(s) the server will never accept " +
                    "(${recovery.rejected.map { it.eventType }}); " +
                    "${isolation.accepted.size} accepted, ${isolation.probes} probes",
            )
            SyncWorker.recordResult(
                "dropped $dropped unacceptable event(s) after ${isolation.probes} probes",
            )

            // The queue is shorter and now contains only events the server can take, so
            // the pass that follows is the one that should always have worked.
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
