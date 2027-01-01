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
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.UpdateStatusOutcome
import com.jeffers.phonediary.data.UpdateStatusStore
import com.jeffers.phonediary.ui.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

private const val TAG = "PD_UPDATE"

/** Receives PackageInstaller's result and removes the verified temporary APK. */
class SelfUpdateInstallReceiver : BroadcastReceiver() {
    @Suppress("LongMethod")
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
        val rawMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        if (packageName != context.packageName) {
            val appContext = context.applicationContext
            val pending = runCatching { goAsync() }.getOrNull()
            RECEIVER_SCOPE.launch {
                try {
                    handleCuratedResult(appContext, packageName, status, versionCode, rawMessage, path, sessionId)
                } finally {
                    runCatching { pending?.finish() }
                }
            }
            return
        }
        val statusStore = UpdateStatusStore(context)
        if (shouldRetainApk(status)) {
            val confirmationIntent =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent
                        .getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        ?.takeIf { intent.resolveActivityFlags(context) }
                } else {
                    @Suppress("DEPRECATION")
                    (intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent)
                }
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

        val appContext = context.applicationContext
        val pending = runCatching { goAsync() }.getOrNull()
        RECEIVER_SCOPE.launch {
            try {
                handleFinalSelfUpdateResult(appContext, status, versionCode, rawMessage, path, sessionId)
            } finally {
                runCatching { pending?.finish() }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun handleFinalSelfUpdateResult(
        context: Context,
        status: Int,
        versionCode: Int,
        rawMessage: String,
        path: String?,
        sessionId: Int,
    ) {
        val statusStore = UpdateStatusStore(context)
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
            val detail = formatFailureMessage(status, rawMessage)
            Log.w(TAG, "update failed: status=$status versionCode=$versionCode message=$rawMessage")
            runCatching {
                CaptureLog.forContext(context).record("DO_SILENT_UPDATE_FAILED", detail)
            }
        }
        PendingUpdateCleanupWorker.cancel(context, sessionId)
        deleteContainedApk(context, path)
    }

    @Suppress("LongParameterList")
    private fun handleCuratedResult(
        context: Context,
        packageName: String,
        status: Int,
        versionCode: Int,
        rawMessage: String,
        path: String?,
        sessionId: Int,
    ) {
        val installed = status == PackageInstaller.STATUS_SUCCESS
        val event = if (installed) "DO_CURATED_UPDATE_INSTALLED" else "DO_CURATED_UPDATE_FAILED"
        val detail =
            if (installed) {
                "Installed curated package $packageName version $versionCode"
            } else {
                "package=$packageName version=$versionCode status=$status message=$rawMessage"
            }
        runCatching { CaptureLog.forContext(context).record(event, detail) }
        // The submit path asks this ledger whether another attempt is allowed, so the result
        // has to reach it: without this line an async rejection (a signature that did not
        // match, a package the platform refused) left `failedCommits` at zero and the updater
        // re-submitted the same package on every sync, for ever (R12-AN-06).
        runCatching {
            val attempts = UpdateAttemptStore(context, scope = UpdateAttemptStore.curatedScope(packageName))
            if (installed) attempts.recordSuccess(versionCode) else attempts.recordFailure(versionCode)
        }.onFailure { error -> Log.w(TAG, "curated attempt result could not be recorded", error) }
        PendingUpdateCleanupWorker.cancel(context, sessionId)
        deleteContainedApk(context, path)
    }

    /**
     * Deletes a staged APK, but only one that resolves inside the updater's own tree.
     *
     * [path] is an intent extra, so it is attacker-shaped until checked: the receiver is
     * exported (the platform delivers PackageInstaller's result to it), and a bare
     * `File(path).delete()` would obey `../../files/diary.db`. Containment is checked on
     * the canonical path so `..` and a symlink are both resolved before the decision.
     */
    private fun deleteContainedApk(
        context: Context,
        path: String?,
    ) {
        val contained =
            containedInstallPath(
                path,
                File(context.noBackupFilesDir, SelfUpdateCache.UPDATES_DIRECTORY),
                File(context.cacheDir, SelfUpdateCache.LEGACY_CACHE_DIRECTORY),
            ) ?: return
        if (!contained.delete()) Log.w(TAG, "staged APK could not be deleted: ${contained.name}")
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
        private val RECEIVER_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private const val UPDATE_CHANNEL_ID = "pd_updates"
        private const val UPDATE_NOTIFICATION_ID = 4301

        /**
         * [path] resolved inside one of [roots], or null.
         *
         * `File.startsWith(File)` compares whole path segments, so `updates-evil` is not
         * inside `updates`; both sides are canonical so `..` and symlinks are resolved
         * first. A blank path, or one that does not parse, is null (nothing to delete).
         */
        internal fun containedInstallPath(
            path: String?,
            vararg roots: File,
        ): File? {
            if (path.isNullOrBlank()) return null
            val candidate = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
            if (!candidate.isFile) return null
            val inside =
                roots.any { root ->
                    runCatching { candidate.startsWith(root.canonicalFile) }.getOrDefault(false)
                }
            return candidate.takeIf { inside }
        }

        /**
         * True when the confirmation intent names a system activity.
         *
         * The intent is what the platform handed us, but it is also a parcelable we act
         * on (`startActivity`), so it is resolved with `MATCH_SYSTEM_ONLY`: a package a user
         * installed cannot claim the confirmation.
         */
        internal fun Intent.resolveActivityFlags(context: Context): Boolean =
            context.packageManager.resolveActivity(
                this,
                android.content.pm.PackageManager.MATCH_SYSTEM_ONLY,
            ) != null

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
