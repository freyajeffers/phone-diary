package com.jeffers.phonediary.push

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Retries connector registration after a distributor or network failure.
 * UnifiedPush callbacks remain short-lived; this worker is the durable retry path.
 */
class PushConnectorRegistrationWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        when (UnifiedPushRegistrar.startConnectorRegistration(applicationContext)) {
            PushConnectorRegistrationAttempt.STARTED,
            PushConnectorRegistrationAttempt.SKIP,
            -> Result.success()
            PushConnectorRegistrationAttempt.RETRY -> Result.retry()
        }

    companion object {
        private const val UNIQUE_WORK = "pd_push_connector_registration"

        private val constraints =
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

        fun enqueueRetry(context: Context) {
            val request =
                OneTimeWorkRequestBuilder<PushConnectorRegistrationWorker>()
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK)
        }
    }
}

enum class PushConnectorRegistrationAttempt {
    STARTED,
    RETRY,
    SKIP,
}
