package com.jeffers.phonediary.update

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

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
                    UpdateAttempt.AWAITING_PARENT ->
                        Log.i(TAG, "a newer release is waiting for a parent to approve its bytes")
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

/**
 * What one update attempt did.
 *
 * [AWAITING_PARENT] is "approve this curated app the phone installs on your behalf". A
 * candidate waiting for the phone's own release pin (KB-W12-02D) is recorded as its status
 * outcome and returns [SKIPPED] from the installer, so it is "not yet" rather than "broken"
 * and spends no part of the two-strike budget that exists for genuinely failing installs.
 */
enum class UpdateAttempt {
    AWAITING_PARENT,
    SKIPPED,
    NO_UPDATE,
    SUBMITTED,
    USER_ACTION_REQUIRED,
}
