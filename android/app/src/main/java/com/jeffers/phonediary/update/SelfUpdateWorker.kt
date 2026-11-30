package com.jeffers.phonediary.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "PD_UPDATE"
private const val UPDATE_INTERVAL_HOURS = 6L
internal const val INSTALL_APK_PATH = "apk_path"
internal const val INSTALL_VERSION_CODE = "version_code"

/** Periodically checks the project's public F-Droid-compatible repository. */
class SelfUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            if (!DeviceOwnerGuard.isOwner(applicationContext)) return@withContext Result.success()
            try {
                when (SelfUpdateInstaller.checkAndInstall(applicationContext)) {
                    UpdateAttempt.SUBMITTED -> Log.i(TAG, "submitted a verified APK for silent installation")
                    UpdateAttempt.USER_ACTION_REQUIRED ->
                        Log.i(TAG, "submitted a verified APK requiring user confirmation")
                    UpdateAttempt.NO_UPDATE -> Log.i(TAG, "no newer release is available")
                    UpdateAttempt.SKIPPED -> Unit
                }
                Result.success()
            } catch (error: IOException) {
                Log.w(TAG, "update check could not reach the repository", error)
                Result.retry()
            } catch (error: SecurityException) {
                Log.e(TAG, "update rejected before installation", error)
                Result.success()
            } catch (error: PackageManager.NameNotFoundException) {
                Log.e(TAG, "installed package metadata could not be read", error)
                Result.success()
            } catch (error: IllegalStateException) {
                Log.e(TAG, "update check failed", error)
                Result.success()
            }
        }
}

enum class UpdateAttempt { SKIPPED, NO_UPDATE, SUBMITTED, USER_ACTION_REQUIRED }

/** WorkManager registration for owner-only background updates. */
object SelfUpdateScheduler {
    const val UNIQUE_WORK = "pd_self_update_periodic"
    const val APP_OPEN_CHECK_ENABLED = true

    fun shouldSchedule(isOwner: Boolean): Boolean = isOwner

    fun shouldStartAppOpenCheck(isChecking: Boolean): Boolean = !isChecking

    fun ensurePeriodic(context: Context) {
        if (!shouldSchedule(DeviceOwnerGuard.isOwner(context))) return
        val constraints =
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
        val request =
            PeriodicWorkRequestBuilder<SelfUpdateWorker>(UPDATE_INTERVAL_HOURS, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }
}

internal object SelfUpdateInstaller {
    const val INDEX_URL = SelfUpdateRepository.INDEX_URL
    private val updateLock = Any()

    @Suppress("DEPRECATION")
    fun checkForUpdate(context: Context): FdroidRelease? =
        synchronized(updateLock) {
            findAvailable(context)
        }

    fun install(
        context: Context,
        release: FdroidRelease,
    ): UpdateAttempt =
        synchronized(updateLock) {
            installRelease(context, release)
        }

    @Suppress("DEPRECATION")
    fun checkAndInstall(context: Context): UpdateAttempt =
        synchronized(updateLock) {
            if (!DeviceOwnerGuard.isOwner(context)) return@synchronized UpdateAttempt.SKIPPED
            val release = findAvailable(context) ?: return@synchronized UpdateAttempt.NO_UPDATE
            installRelease(context, release)
        }

    @Suppress("DEPRECATION")
    private fun findAvailable(context: Context): FdroidRelease? {
        val installed = installedPackage(context)
        val currentVersionCode =
            installed.longVersionCode
                .takeIf { it <= Int.MAX_VALUE }
                ?.toInt()
                ?: return null
        val currentVersionName = installed.versionName ?: return null
        return FdroidUpdateIndex.newestAvailable(
            raw = SelfUpdateRepository.fetchIndex(),
            packageName = BuildConfig.APPLICATION_ID,
            currentVersionCode = currentVersionCode,
            currentVersionName = currentVersionName,
        )
    }

    @Suppress("DEPRECATION")
    private fun installRelease(
        context: Context,
        release: FdroidRelease,
    ): UpdateAttempt {
        val installed = installedPackage(context)
        if (release.versionCode <= installed.longVersionCode) {
            Log.i(TAG, "version name is newer but Android versionCode is not installable")
            return UpdateAttempt.NO_UPDATE
        }

        val apk = SelfUpdateRepository.downloadAndVerify(context, release)
        var submitted = false
        try {
            SelfUpdatePackageInstaller.verifyArchiveIdentity(context, apk, release)
            val isOwner = DeviceOwnerGuard.isOwner(context)
            SelfUpdatePackageInstaller.submit(context, release, apk)
            submitted = true
            return if (isOwner) UpdateAttempt.SUBMITTED else UpdateAttempt.USER_ACTION_REQUIRED
        } finally {
            if (!submitted) apk.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun installedPackage(context: Context) =
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
}

/** Receives PackageInstaller's result and removes the verified temporary APK. */
class SelfUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val status =
            intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE,
            )
        val versionCode = intent.getIntExtra(INSTALL_VERSION_CODE, 0)
        val path = intent.getStringExtra(INSTALL_APK_PATH)
        if (shouldRetainApk(status)) {
            @Suppress("DEPRECATION")
            val confirmationIntent =
                intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
            if (confirmationIntent == null) {
                Log.e(TAG, "user confirmation was requested without a system intent")
                return
            }
            try {
                confirmationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(confirmationIntent)
                Log.i(TAG, "started system confirmation for versionCode=$versionCode")
            } catch (error: SecurityException) {
                Log.e(TAG, "system confirmation could not be started", error)
            } catch (error: android.content.ActivityNotFoundException) {
                Log.e(TAG, "system confirmation activity was not found", error)
            }
            return
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            Log.i(TAG, "update installed: versionCode=$versionCode")
        } else {
            val message =
                intent
                    .getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    .orEmpty()
            Log.w(TAG, "update failed: status=$status versionCode=$versionCode message=$message")
        }
        path?.let { File(it).delete() }
    }

    companion object {
        internal fun shouldRetainApk(status: Int): Boolean = status == PackageInstaller.STATUS_PENDING_USER_ACTION
    }
}
