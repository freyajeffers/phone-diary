package com.jeffers.phonediary.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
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
import com.jeffers.phonediary.data.AccessibilityState
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.sync.SyncScheduler
import kotlinx.coroutines.CancellationException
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
                SelfUpdateCache.clearStalePartialDownloads(context)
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
                    UpdateAttempt.AWAITING_PARENT ->
                        Log.i(TAG, "a newer release is waiting for a parent to approve its bytes")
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
            // W14-01 §2: zero background APK downloads on metered networks. The daily
            // update check is the only background consumer of an APK, and it waits for an
            // unmetered network rather than spending a prepaid plan.
            val constraints =
                Constraints
                    .Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresStorageNotLow(true)
                    .build()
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
            // Parent-triggered "check for updates now" is still a background download: it
            // waits for an unmetered network like the daily check.
            val constraints =
                Constraints
                    .Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresStorageNotLow(true)
                    .build()
            val request =
                OneTimeWorkRequestBuilder<SilentUpdaterWorker>()
                    .setConstraints(constraints)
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
        if (intent.action != Intent.ACTION_PACKAGE_REPLACED) return
        runCatching {
            PackageReplacedWorker.enqueue(context)
        }.onFailure {
            Log.e(TAG, "could not enqueue post-replacement work", it)
        }
    }
}

private const val PACKAGE_REPLACED_WORK = "pd_package_replaced"

/** Completes post-install cleanup and managed accessibility re-arm outside receiver time limits. */
class PackageReplacedWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val context = applicationContext
            try {
                SelfUpdateCache.clearUpdateCache(context)
                // Before anything else: did we wake up on the binary we were told to run?
                runCatching { InstalledBinaryReport.check(context) }
                if (!DeviceOwnerGuard.isOwner(context)) return@withContext Result.success()

                CaptureLog.forContext(context).record(
                    "DO_SILENT_UPDATE_INSTALLED",
                    "Phone Diary restarted its managed update check after replacement",
                )
                SilentUpdaterWorker.enqueuePeriodic(context)
                runCatching {
                    SyncScheduler.ensurePeriodic(context)
                    SyncScheduler.syncNow(context)
                }

                val guardOnBefore = guardOn(context)
                val rearmSucceeded =
                    if (DeviceOwnerGuard.shouldRearm(true, guardOnBefore)) {
                        DeviceOwnerGuard.rearm(context)
                    } else {
                        false
                    }
                val guardOnAfter = guardOn(context)
                if (!DeviceOwnerGuard.isRearmComplete(true, guardOnBefore, rearmSucceeded, guardOnAfter)) {
                    Log.w(TAG, "managed accessibility guard did not persist after replacement")
                    return@withContext Result.retry()
                }
                Result.success()
            } catch (error: CancellationException) {
                throw error
            } catch (error: SecurityException) {
                retryAfterReplacementFailure(error)
            } catch (error: IllegalArgumentException) {
                retryAfterReplacementFailure(error)
            } catch (error: IllegalStateException) {
                retryAfterReplacementFailure(error)
            }
        }

    private fun retryAfterReplacementFailure(error: RuntimeException): Result {
        Log.w(TAG, "post-replacement work failed; retrying", error)
        return Result.retry()
    }

    private fun guardOn(context: Context): Boolean {
        val cr = context.contentResolver
        val enabled = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val master = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        return AccessibilityState.isOn(enabled, master)
    }

    companion object {
        fun enqueue(context: Context) {
            val request =
                OneTimeWorkRequestBuilder<PackageReplacedWorker>()
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                PACKAGE_REPLACED_WORK,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }
}
