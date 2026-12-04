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
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * Durable handoff for endpoint mutations.
 *
 * UnifiedPush binds [UnifiedPushService] for a short callback window. Endpoint
 * registration therefore cannot depend on a coroutine surviving service
 * teardown; this worker persists the attempt across process death and network
 * loss without making the app a permanent foreground service.
 */
class PushRegistrationWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        when (inputData.getString(INPUT_OPERATION)) {
            OP_REGISTER -> resultOf(UnifiedPushRegistrar.registerStoredEndpoint(applicationContext))
            OP_UNREGISTER -> resultOf(PushEndpointCleanup.unregisterStoredEndpoint(applicationContext))
            else -> Result.failure()
        }

    private fun resultOf(attempt: PushRegistrationAttempt): Result =
        when (attempt) {
            PushRegistrationAttempt.SUCCESS -> Result.success()
            PushRegistrationAttempt.RETRY -> Result.retry()
            PushRegistrationAttempt.SKIP -> Result.success()
        }

    companion object {
        private const val INPUT_OPERATION = "operation"
        private const val OP_REGISTER = "register"
        private const val OP_UNREGISTER = "unregister"
        private const val UNIQUE_REGISTER_WORK = "pd_push_endpoint_register"
        private const val UNIQUE_UNREGISTER_WORK = "pd_push_endpoint_unregister"

        private val constraints =
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

        fun enqueueRegistration(context: Context) {
            enqueue(context, OP_REGISTER)
        }

        fun enqueueUnregistration(context: Context) {
            enqueue(context, OP_UNREGISTER)
        }

        fun cancelRegistration(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_REGISTER_WORK)
        }

        fun cancelUnregistration(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_UNREGISTER_WORK)
        }

        private fun enqueue(
            context: Context,
            operation: String,
        ) {
            val uniqueName =
                if (operation == OP_REGISTER) UNIQUE_REGISTER_WORK else UNIQUE_UNREGISTER_WORK
            val request =
                OneTimeWorkRequestBuilder<PushRegistrationWorker>()
                    .setInputData(workDataOf(INPUT_OPERATION to operation))
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                uniqueName,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }
}

enum class PushRegistrationAttempt {
    SUCCESS,
    RETRY,
    SKIP,
}
