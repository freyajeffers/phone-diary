package com.jeffers.phonediary.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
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
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "PD_UPDATE"
internal const val INSTALL_APK_PATH = "apk_path"
internal const val INSTALL_VERSION_CODE = "version_code"
internal const val INSTALL_PACKAGE_NAME = "package_name"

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
            findAvailableAndRecord(context)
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
                val managedPolicy = currentUpdatePolicy(context)
                CuratedUpdateInstaller.install(context, managedPolicy)
                val release = findAvailableAndRecord(context) ?: return@withLock UpdateAttempt.NO_UPDATE
                installIfAllowed(context, release)
            }
        }

    private fun installIfAllowed(
        context: Context,
        release: FdroidRelease,
    ): UpdateAttempt {
        val attemptStore = UpdateAttemptStore(context)
        val statusStore = UpdateStatusStore(context)
        if (!attemptStore.canAttempt(release.versionCode)) {
            Log.w(TAG, "candidate ${release.versionCode} is halted after repeated install failures")
            statusStore.recordOutcome(
                checkedAtEpochMillis = System.currentTimeMillis(),
                outcome = UpdateStatusOutcome.HALTED,
                candidateVersionCode = release.versionCode,
            )
            return UpdateAttempt.SKIPPED
        }
        val result =
            try {
                installRelease(context, release)
            } catch (error: IOException) {
                recordInstallFailure(statusStore, release, error)
            } catch (error: SecurityException) {
                recordInstallFailure(statusStore, release, error)
            } catch (error: PackageManager.NameNotFoundException) {
                recordInstallFailure(statusStore, release, error)
            } catch (error: IllegalArgumentException) {
                recordInstallFailure(statusStore, release, error)
            } catch (error: IllegalStateException) {
                recordInstallFailure(statusStore, release, error)
            }
        val outcome =
            when (result) {
                UpdateAttempt.SUBMITTED -> UpdateStatusOutcome.SUBMITTED
                UpdateAttempt.USER_ACTION_REQUIRED -> UpdateStatusOutcome.USER_ACTION_REQUIRED
                UpdateAttempt.NO_UPDATE -> UpdateStatusOutcome.NO_UPDATE
                UpdateAttempt.SKIPPED -> UpdateStatusOutcome.HALTED
            }
        statusStore.recordOutcome(
            checkedAtEpochMillis = System.currentTimeMillis(),
            outcome = outcome,
            candidateVersionCode = release.versionCode,
        )
        if (result == UpdateAttempt.SUBMITTED || result == UpdateAttempt.USER_ACTION_REQUIRED) {
            attemptStore.recordSubmitted(release.versionCode)
        }
        return result
    }

    private fun recordInstallFailure(
        statusStore: UpdateStatusStore,
        release: FdroidRelease,
        error: Throwable,
    ): Nothing {
        statusStore.recordOutcome(
            checkedAtEpochMillis = System.currentTimeMillis(),
            outcome = UpdateStatusOutcome.FAILED,
            candidateVersionCode = release.versionCode,
            detail = error.javaClass.simpleName,
        )
        throw error
    }

    private fun findAvailableAndRecord(context: Context): FdroidRelease? {
        val statusStore = UpdateStatusStore(context)
        return try {
            val release = findAvailable(context)
            statusStore.recordCheck(System.currentTimeMillis(), release?.versionCode)
            release
        } catch (error: IOException) {
            recordCheckFailure(statusStore, error)
        } catch (error: SecurityException) {
            recordCheckFailure(statusStore, error)
        } catch (error: PackageManager.NameNotFoundException) {
            recordCheckFailure(statusStore, error)
        } catch (error: IllegalArgumentException) {
            recordCheckFailure(statusStore, error)
        } catch (error: IllegalStateException) {
            recordCheckFailure(statusStore, error)
        }
    }

    private fun recordCheckFailure(
        statusStore: UpdateStatusStore,
        error: Throwable,
    ): Nothing {
        statusStore.recordOutcome(
            checkedAtEpochMillis = System.currentTimeMillis(),
            outcome = UpdateStatusOutcome.FAILED,
            detail = error.javaClass.simpleName,
        )
        throw error
    }

    @Suppress("DEPRECATION")
    private fun findAvailable(context: Context): FdroidRelease? {
        val managedPolicy = currentUpdatePolicy(context)
        if (!managedPolicy.autoUpdate ||
            !SelfUpdatePolicy.allowsPackage(managedPolicy, BuildConfig.APPLICATION_ID)
        ) {
            return null
        }
        val repositoryBaseUrl = SelfUpdatePolicy.repositoryBaseUrl(managedPolicy) ?: return null
        val installed = installedPackage(context)
        val currentVersionCode =
            installed.longVersionCode
                .takeIf { it <= Int.MAX_VALUE }
                ?.toInt()
                ?: return null
        val currentVersionName = installed.versionName ?: return null
        return FdroidUpdateIndex.newestAvailable(
            raw = SelfUpdateRepository.fetchIndex(repositoryBaseUrl),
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
        val managedPolicy = currentUpdatePolicy(context)
        if (!managedPolicy.autoUpdate ||
            !SelfUpdatePolicy.allowsPackage(managedPolicy, BuildConfig.APPLICATION_ID)
        ) {
            return UpdateAttempt.NO_UPDATE
        }
        val repositoryBaseUrl =
            SelfUpdatePolicy.repositoryBaseUrl(managedPolicy) ?: return UpdateAttempt.NO_UPDATE
        val installed = installedPackage(context)
        if (release.versionCode <= installed.longVersionCode) {
            Log.i(TAG, "version name is newer but Android versionCode is not installable")
            return UpdateAttempt.NO_UPDATE
        }

        val apk = SelfUpdateRepository.downloadAndVerify(context, release, repositoryBaseUrl)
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

    private fun currentUpdatePolicy(context: Context): ManagedDevicePolicy =
        if (!DeviceOwnerGuard.isOwner(context)) {
            ManagedDevicePolicy()
        } else {
            PolicyStore(context)
                .load()
                ?.let { ManagedDevicePolicy.fromBody(it.body) }
                ?: ManagedDevicePolicy()
        }

    @Suppress("DEPRECATION")
    private fun installedPackage(context: Context) =
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
}

private object CuratedUpdateInstaller {
    fun install(
        context: Context,
        managedPolicy: ManagedDevicePolicy,
    ) {
        if (!managedPolicy.autoUpdate) return
        val repositoryBaseUrl = SelfUpdatePolicy.repositoryBaseUrl(managedPolicy) ?: return
        val curatedPackages =
            SelfUpdatePolicy
                .packages(managedPolicy)
                .filterNot { it == BuildConfig.APPLICATION_ID }
        if (curatedPackages.isEmpty()) return
        val rawIndex = SelfUpdateRepository.fetchIndex(repositoryBaseUrl)
        curatedPackages.forEach { packageName ->
            val installed = installedPackage(context, packageName)
            val currentVersionCode =
                installed
                    ?.longVersionCode
                    ?.takeIf { it <= Int.MAX_VALUE }
                    ?.toInt()
                    ?: 0
            val currentVersionName = installed?.versionName ?: "0"
            val release =
                FdroidUpdateIndex.newestAvailable(
                    raw = rawIndex,
                    packageName = packageName,
                    currentVersionCode = currentVersionCode,
                    currentVersionName = currentVersionName,
                ) ?: return@forEach
            var apk: File? = null
            var submitted = false
            try {
                apk = SelfUpdateRepository.downloadAndVerify(context, release, repositoryBaseUrl)
                SelfUpdatePackageInstaller.verifyArchiveIdentity(context, apk, release, packageName)
                SelfUpdatePackageInstaller.submit(context, packageName, release, apk)
                submitted = true
                CaptureLog.forContext(context).record(
                    "DO_CURATED_UPDATE_SUBMITTED",
                    "Submitted curated package $packageName version ${release.versionCode}",
                )
            } catch (error: IOException) {
                recordFailure(context, packageName, release, error)
            } catch (error: SecurityException) {
                recordFailure(context, packageName, release, error)
            } catch (error: PackageManager.NameNotFoundException) {
                recordFailure(context, packageName, release, error)
            } catch (error: IllegalArgumentException) {
                recordFailure(context, packageName, release, error)
            } catch (error: IllegalStateException) {
                recordFailure(context, packageName, release, error)
            } finally {
                if (!submitted) apk?.delete()
            }
        }
    }

    private fun recordFailure(
        context: Context,
        packageName: String,
        release: FdroidRelease,
        error: Throwable,
    ) {
        Log.w(TAG, "curated package update rejected: $packageName ${release.versionCode}", error)
        runCatching {
            CaptureLog.forContext(context).record(
                "DO_CURATED_UPDATE_FAILED",
                "package=$packageName version=${release.versionCode} reason=${error.javaClass.simpleName}",
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun installedPackage(
        context: Context,
        packageName: String,
    ): PackageInfo? {
        val result =
            runCatching {
                context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        return result.getOrNull()
    }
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
        val packageName = intent.getStringExtra(INSTALL_PACKAGE_NAME).orEmpty().ifBlank { context.packageName }
        if (packageName != context.packageName) {
            handleCuratedResult(context, packageName, status, versionCode, intent, path, sessionId)
            return
        }
        val statusStore = UpdateStatusStore(context)
        if (shouldRetainApk(status)) {
            @Suppress("DEPRECATION")
            val confirmationIntent =
                intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
            if (confirmationIntent == null) {
                statusStore.recordOutcome(
                    checkedAtEpochMillis = System.currentTimeMillis(),
                    outcome = UpdateStatusOutcome.FAILED,
                    candidateVersionCode = versionCode,
                    detail = "missing_confirmation_intent",
                )
                Log.e(TAG, "user confirmation was requested without a system intent")
                cleanupPendingInstall(context, path, sessionId)
                return
            }
            statusStore.recordOutcome(
                checkedAtEpochMillis = System.currentTimeMillis(),
                outcome = UpdateStatusOutcome.USER_ACTION_REQUIRED,
                candidateVersionCode = versionCode,
            )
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
            statusStore.recordOutcome(
                checkedAtEpochMillis = System.currentTimeMillis(),
                outcome = UpdateStatusOutcome.INSTALLED,
                candidateVersionCode = versionCode,
            )
            UpdateAttemptStore(context).recordSuccess(versionCode)
            Log.i(TAG, "update installed: versionCode=$versionCode")
            runCatching {
                CaptureLog.forContext(context).record(
                    "DO_SILENT_UPDATE_INSTALLED",
                    "Installed Phone Diary update $versionCode",
                )
            }
        } else {
            statusStore.recordOutcome(
                checkedAtEpochMillis = System.currentTimeMillis(),
                outcome = UpdateStatusOutcome.FAILED,
                candidateVersionCode = versionCode,
                detail = "package_installer_status_$status",
            )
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

    private fun handleCuratedResult(
        context: Context,
        packageName: String,
        status: Int,
        versionCode: Int,
        intent: Intent,
        path: String?,
        sessionId: Int,
    ) {
        val rawMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val event =
            if (status == PackageInstaller.STATUS_SUCCESS) {
                "DO_CURATED_UPDATE_INSTALLED"
            } else {
                "DO_CURATED_UPDATE_FAILED"
            }
        val detail =
            if (status == PackageInstaller.STATUS_SUCCESS) {
                "Installed curated package $packageName version $versionCode"
            } else {
                "package=$packageName version=$versionCode status=$status message=$rawMessage"
            }
        runCatching { CaptureLog.forContext(context).record(event, detail) }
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
