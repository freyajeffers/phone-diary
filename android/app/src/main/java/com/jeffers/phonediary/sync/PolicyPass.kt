package com.jeffers.phonediary.sync

import android.content.Context
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyApplier
import com.jeffers.phonediary.data.PolicyStore

/**
 * The pass's policy step: verify what the server published, store it, and re-arm periodic
 * sync when it changed the cadence.
 *
 * A step of its own rather than another function inside `SyncWorker.kt`: the pass reads as
 * the sequence of steps, both apply sites have to share this one, and the file has a Detekt
 * `TooManyFunctions` budget to stay inside.
 *
 * The interval is `rules.capture.sync_minutes`, which is only learned here, so nothing used
 * to touch the periodic request that was scheduled at first launch: a parent moving the
 * phone from every four hours to every fifteen minutes waited out the four hours. Both apply
 * sites go through this function — the pass's own and the `policy_refresh` command's — so
 * neither can forget to re-arm.
 */
internal fun applyPolicy(
    api: PhoneDiaryApi,
    context: Context,
): PolicyApplier.Outcome? =
    SyncCadence.applyAndReschedule(
        readMinutes = { PolicyStore(context).capture().syncMinutes },
        reschedule = { SyncScheduler.ensurePeriodic(context) },
        apply = {
            // Fail-closed: the three-argument form hands the applier its context, so the
            // management rules that came with the policy are installed before it is
            // acknowledged. An exception leaves the stored policy alone and the pass going.
            runCatching { PolicyApplier.apply(api, PolicyStore(context), context) }
                .getOrDefault(null)
        },
    )
