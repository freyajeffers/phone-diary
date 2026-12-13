package com.jeffers.phonediary.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.jeffers.phonediary.data.PolicyStore
import java.util.concurrent.TimeUnit

object SyncScheduler {
    /** WorkManager's floor for periodic work. */
    private val constraints =
        Constraints
            .Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

    /**
     * The interval is the policy's, floored at 15 minutes because that is the
     * shortest period WorkManager will run at all. Asking for less would not
     * schedule more often; it would silently be rounded, which is worse than a
     * documented floor.
     */
    fun ensurePeriodic(context: Context) {
        val minutes = PolicyStore(context).capture().syncMinutes
        val request =
            PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            SyncWorker.UNIQUE_PERIODIC,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    /** Runs once soon, for the case where the parent is watching the portal. */
    fun syncNow(context: Context) {
        val request =
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            SyncWorker.UNIQUE_NOW,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(SyncWorker.UNIQUE_PERIODIC)
        WorkManager.getInstance(context).cancelUniqueWork(SyncWorker.UNIQUE_NOW)
    }
}
