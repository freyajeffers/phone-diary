package com.jeffers.phonediary.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.data.CaptureLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "PD_SILENT_UPDATE"

/** Daily, single-flight updater used by Device Owner phones and ordinary install checks. */
class SilentUpdaterWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val context = applicationContext
            try {
                val attempt =
                    if (DeviceOwnerGuard.isOwner(context)) {
                        SelfUpdateInstaller.checkAndInstall(context)
                    } else {
                        SelfUpdateInstaller.checkForUpdate(context)?.let { release ->
                            SelfUpdateInstaller.install(context, release)
                        } ?: UpdateAttempt.NO_UPDATE
                    }
                when (attempt) {
                    UpdateAttempt.SUBMITTED ->
                        CaptureLog.forContext(context).record(
                            "DO_SILENT_UPDATE_SUBMITTED",
                            "A verified update was handed to Android for installation",
                        )
                    UpdateAttempt.USER_ACTION_REQUIRED ->
                        CaptureLog.forContext(context).record(
                            "UPDATE_USER_ACTION_REQUIRED",
                            "Android is waiting for confirmation before installing the update",
                        )
                    UpdateAttempt.NO_UPDATE -> Log.i(TAG, "no newer release is available")
                    UpdateAttempt.SKIPPED -> Unit
                }
                Result.success()
            } catch (error: IOException) {
                Log.w(TAG, "update repository unavailable", error)
                Result.retry()
            } catch (error: SecurityException) {
                CaptureLog.forContext(context).record(
                    "DO_SILENT_UPDATE_FAILED",
                    "The update was rejected before installation: ${error.message ?: "verification failed"}",
                )
                Result.success()
            } catch (error: IllegalArgumentException) {
                recordRuntimeFailure(context, error)
                Result.success()
            } catch (error: IllegalStateException) {
                recordRuntimeFailure(context, error)
                Result.success()
            }
        }

    private fun recordRuntimeFailure(
        context: Context,
        error: RuntimeException,
    ) {
        Log.e(TAG, "update attempt failed", error)
        CaptureLog.forContext(context).record(
            "DO_SILENT_UPDATE_FAILED",
            "The update attempt failed: ${error.message ?: "invalid updater state"}",
        )
    }

    companion object {
        const val PERIODIC_WORK = "pd_silent_update_daily"
        const val IMMEDIATE_WORK = "pd_silent_update_now"

        fun enqueuePeriodic(context: Context) {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val request =
                PeriodicWorkRequestBuilder<SilentUpdaterWorker>(1, TimeUnit.DAYS)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                    .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        fun enqueueNow(context: Context) {
            val request =
                OneTimeWorkRequestBuilder<SilentUpdaterWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }
    }
}

class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (!DeviceOwnerGuard.isOwner(context)) return
        CaptureLog.forContext(context).record(
            "DO_SILENT_UPDATE_INSTALLED",
            "Phone Diary restarted its managed update check after replacement",
        )
        SilentUpdaterWorker.enqueuePeriodic(context)
        runCatching {
            com.jeffers.phonediary.sync.SyncScheduler
                .syncNow(context)
        }
    }
}
