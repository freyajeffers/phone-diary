package com.jeffers.phonediary.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.R
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerLifecycleCoordinator
import com.jeffers.phonediary.data.CaptureLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "PD_UPDATE"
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
                SelfUpdateCache.clearStalePartialDownloads(applicationContext)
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

    /** Device Owner phones update silently in the background rather than prompting the child. */
    fun shouldPromptOnAppOpen(
        isOwner: Boolean,
        isChecking: Boolean,
    ): Boolean = !isOwner && shouldStartAppOpenCheck(isChecking)

    fun ensurePeriodic(context: Context) {
        if (!shouldSchedule(DeviceOwnerGuard.isOwner(context))) return
        SilentUpdaterWorker.enqueuePeriodic(context)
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
            DeviceOwnerLifecycleCoordinator.withLock { installIfAllowed(context, release) }
        }

    @Suppress("DEPRECATION")
    fun checkAndInstall(context: Context): UpdateAttempt =
        synchronized(updateLock) {
            DeviceOwnerLifecycleCoordinator.withLock {
                if (!DeviceOwnerGuard.isOwner(context)) return@withLock UpdateAttempt.SKIPPED
                val release = findAvailable(context) ?: return@withLock UpdateAttempt.NO_UPDATE
                installIfAllowed(context, release)
            }
        }

    private fun installIfAllowed(
        context: Context,
        release: FdroidRelease,
    ): UpdateAttempt {
        val attemptStore = UpdateAttemptStore(context)
        if (!attemptStore.canAttempt(release.versionCode)) {
            Log.w(TAG, "candidate ${release.versionCode} is halted after repeated install failures")
            return UpdateAttempt.SKIPPED
        }
        val result = installRelease(context, release)
        if (result == UpdateAttempt.SUBMITTED || result == UpdateAttempt.USER_ACTION_REQUIRED) {
            attemptStore.recordSubmitted(release.versionCode)
        }
        return result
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
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (shouldRetainApk(status)) {
            @Suppress("DEPRECATION")
            val confirmationIntent =
                intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
            if (confirmationIntent == null) {
                Log.e(TAG, "user confirmation was requested without a system intent")
                cleanupPendingInstall(context, path, sessionId)
                return
            }
            val notificationPosted =
                postConfirmationNotification(context, versionCode, sessionId, confirmationIntent)
            val activityStarted = handlePendingUserAction(context, versionCode, confirmationIntent)
            if (shouldDeletePendingApk(
                    confirmationIntentPresent = true,
                    activityStarted = activityStarted,
                    notificationPosted = notificationPosted,
                )
            ) {
                cleanupPendingInstall(context, path, sessionId)
            } else {
                PendingUpdateCleanupWorker.enqueue(context, path, sessionId)
            }
            return
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            UpdateAttemptStore(context).recordSuccess(versionCode)
            Log.i(TAG, "update installed: versionCode=$versionCode")
            runCatching {
                CaptureLog.forContext(context).record(
                    "DO_SILENT_UPDATE_INSTALLED",
                    "Installed Phone Diary update $versionCode",
                )
            }
        } else {
            UpdateAttemptStore(context).recordFailure(versionCode)
            val rawMessage =
                intent
                    .getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    .orEmpty()
            val detail = formatFailureMessage(status, rawMessage)
            Log.w(TAG, "update failed: status=$status versionCode=$versionCode message=$rawMessage")
            runCatching {
                CaptureLog.forContext(context).record("DO_SILENT_UPDATE_FAILED", detail)
            }
        }
        PendingUpdateCleanupWorker.cancel(context, sessionId)
        path?.let { File(it).delete() }
    }

    private fun handlePendingUserAction(
        context: Context,
        versionCode: Int,
        confirmationIntent: Intent,
    ): Boolean {
        confirmationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Android 14+ blocks background activity launches from BroadcastReceivers silently.
        return try {
            context.startActivity(confirmationIntent)
            Log.i(TAG, "started system confirmation for versionCode=$versionCode")
            true
        } catch (error: SecurityException) {
            Log.e(TAG, "system confirmation could not be started", error)
            false
        } catch (error: android.content.ActivityNotFoundException) {
            Log.e(TAG, "system confirmation activity was not found", error)
            false
        }
    }

    private fun postConfirmationNotification(
        context: Context,
        versionCode: Int,
        sessionId: Int,
        confirmationIntent: Intent,
    ): Boolean {
        val granted =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                NotificationManagerCompat.from(context).areNotificationsEnabled()
            }
        if (!granted) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching {
            if (manager.getNotificationChannel(UPDATE_CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        UPDATE_CHANNEL_ID,
                        "App updates",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                )
            }
            val tapIntent =
                PendingIntent.getActivity(
                    context,
                    sessionId.takeIf { it >= 0 } ?: versionCode,
                    confirmationIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val notification =
                NotificationCompat
                    .Builder(context, UPDATE_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_phone_diary)
                    .setContentTitle("Phone Diary update ready")
                    .setContentText("Tap to finish installing the verified update.")
                    .setAutoCancel(true)
                    .setContentIntent(tapIntent)
                    .build()
            NotificationManagerCompat.from(context).notify(UPDATE_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    private fun cleanupPendingInstall(
        context: Context,
        path: String?,
        sessionId: Int,
    ) {
        PendingUpdateCleanupWorker.cancel(context, sessionId)
        if (sessionId >= 0) {
            runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
        }
        path?.let { File(it).delete() }
    }

    companion object {
        private const val UPDATE_CHANNEL_ID = "pd_updates"
        private const val UPDATE_NOTIFICATION_ID = 4301

        internal fun shouldRetainApk(status: Int): Boolean = status == PackageInstaller.STATUS_PENDING_USER_ACTION

        internal fun shouldDeletePendingApk(
            confirmationIntentPresent: Boolean,
            activityStarted: Boolean,
            notificationPosted: Boolean = false,
        ): Boolean = !confirmationIntentPresent || (!activityStarted && !notificationPosted)

        internal fun formatFailureMessage(
            status: Int,
            rawMessage: String,
        ): String {
            val suffix =
                rawMessage
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?.let { ": $it" }
                    .orEmpty()
            return "Android PackageInstaller rejected the update (status $status)$suffix"
        }
    }
}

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
