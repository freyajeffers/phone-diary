package com.jeffers.phonediary.update

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.TimeUnit

private const val PENDING_CLEANUP_PATH = "pending_apk_path"
private const val PENDING_CLEANUP_SESSION = "pending_session_id"
private const val PENDING_CLEANUP_DELAY_HOURS = 24L

/** Bounds normal-install pending sessions so abandoned confirmation flows cannot retain APKs forever. */
class PendingUpdateCleanupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        inputData.getString(PENDING_CLEANUP_PATH)?.let { File(it).delete() }
        val sessionId = inputData.getInt(PENDING_CLEANUP_SESSION, -1)
        if (sessionId >= 0) {
            runCatching { applicationContext.packageManager.packageInstaller.abandonSession(sessionId) }
        }
        return Result.success()
    }

    companion object {
        private fun workName(sessionId: Int): String = "pd_pending_update_cleanup_$sessionId"

        fun enqueue(
            context: Context,
            path: String?,
            sessionId: Int,
        ) {
            if (path == null && sessionId < 0) return
            val input =
                if (path == null) {
                    workDataOf(PENDING_CLEANUP_SESSION to sessionId)
                } else {
                    workDataOf(
                        PENDING_CLEANUP_PATH to path,
                        PENDING_CLEANUP_SESSION to sessionId,
                    )
                }
            val request =
                OneTimeWorkRequestBuilder<PendingUpdateCleanupWorker>()
                    .setInputData(input)
                    .setInitialDelay(PENDING_CLEANUP_DELAY_HOURS, TimeUnit.HOURS)
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                workName(sessionId),
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        fun cancel(
            context: Context,
            sessionId: Int,
        ) {
            if (sessionId >= 0) {
                WorkManager.getInstance(context).cancelUniqueWork(workName(sessionId))
            }
        }
    }
}
