package com.jeffers.phonediary.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.util.Log
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerLifecycleCoordinator
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.UpdateStatusOutcome
import com.jeffers.phonediary.data.UpdateStatusStore
import java.io.File
import java.io.IOException

private const val TAG = "PD_UPDATE"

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
            } catch (pending: ParentPinPending) {
                // "Not yet" rather than "broken": nothing is downloaded, nothing is
                // recorded against the candidate's two-strike budget, and the status screen
                // says which parent action the phone is waiting on (KB-W12-02D, RG-03).
                Log.i(TAG, "candidate ${release.versionCode} is waiting for a parent pin: ${pending.reason}")
                statusStore.recordOutcome(
                    checkedAtEpochMillis = System.currentTimeMillis(),
                    outcome = UpdateStatusOutcome.AWAITING_PARENT_PIN,
                    candidateVersionCode = release.versionCode,
                )
                return UpdateAttempt.SKIPPED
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
                UpdateAttempt.AWAITING_PARENT -> UpdateStatusOutcome.AWAITING_PARENT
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
            raw = SelfUpdateRepository.fetchVerifiedIndex(context, repositoryBaseUrl),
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
        if (DeviceOwnerGuard.isOwner(context)) {
            val decision =
                UpdateInstallPolicy.decision(
                    UpdateInstallPolicy.currentPolicy(context),
                    BuildConfig.APPLICATION_ID,
                    release,
                    installed.longVersionCode,
                )
            if (decision is UpdateInstallPolicy.Decision.Refused) {
                // "Not yet" rather than "broken": nothing is downloaded and no failure is
                // recorded against the candidate, so approving it later can still install it.
                Log.w(TAG, "candidate ${release.versionCode} is not parent-approved: ${decision.reason}")
                runCatching {
                    CaptureLog.forContext(context).record(
                        "DO_SILENT_UPDATE_AWAITING_PARENT",
                        "version=${release.versionCode} reason=${decision.reason}",
                    )
                }
                return UpdateAttempt.AWAITING_PARENT
            }
        }

        // The phone's own release gate (KB-W12-02D). Unlike the curated check above this runs
        // for every install, Device Owner or not: a latched household's phone must not be
        // handed a build the parents never pinned, whichever install path reaches it.
        val pin = managedPolicy.selfUpdatePin
        val pinRefusal =
            SelfUpdatePinGate.refusal(
                context = context,
                pin = pin,
                release = release,
                installedVersionCode = installed.longVersionCode,
            )
        if (pinRefusal != null) {
            Log.w(TAG, "candidate ${release.versionCode} is not parent-pinned: $pinRefusal")
            runCatching {
                CaptureLog.forContext(context).record(
                    "DO_SILENT_UPDATE_AWAITING_PARENT_PIN",
                    "version=${release.versionCode} reason=$pinRefusal",
                )
            }
            throw ParentPinPending(pinRefusal)
        }

        val apk = SelfUpdateRepository.downloadAndVerify(context, release, repositoryBaseUrl)
        var submitted = false
        try {
            SelfUpdatePackageInstaller.verifyArchiveIdentity(context, apk, release)
            SelfUpdatePinGate.verifyDownloaded(context, pin, apk, release)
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
        val rawIndex = SelfUpdateRepository.fetchVerifiedIndex(context, repositoryBaseUrl)
        curatedPackages.forEach { packageName ->
            val installed = installedPackage(context, packageName)
            if (installed == null) {
                // Installing a package the phone does not have is a decision, not an update.
                // Only the family's own app arrives that way, through pairing.
                recordRefused(context, packageName, null, PackageReleaseGate.REASON_NOT_INSTALLED)
                return@forEach
            }
            val currentVersionCode = installed.longVersionCode.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: 0
            val currentVersionName = installed.versionName ?: "0"
            val release =
                FdroidUpdateIndex.newestAvailable(
                    raw = rawIndex,
                    packageName = packageName,
                    currentVersionCode = currentVersionCode,
                    currentVersionName = currentVersionName,
                ) ?: return@forEach
            val verdict =
                PackageReleaseGate.decide(
                    gate = SelfUpdatePolicy.gateFor(managedPolicy, packageName),
                    candidate = UpdateInstallPolicy.candidateOf(release, installed.longVersionCode, packageName),
                    nowEpochMillis = System.currentTimeMillis(),
                )
            if (verdict is PackageReleaseGate.Verdict.Refused) {
                recordRefused(context, packageName, release, verdict.reason)
                return@forEach
            }
            val attemptStore = UpdateAttemptStore(context, scope = UpdateAttemptStore.curatedScope(packageName))
            if (!attemptStore.canAttempt(release.versionCode)) {
                Log.w(TAG, "curated candidate halted: $packageName ${release.versionCode}")
                runCatching {
                    CaptureLog.forContext(context).record(
                        "DO_CURATED_UPDATE_HALTED",
                        "Skipped curated package $packageName version ${release.versionCode} after repeated failures",
                    )
                }
                return@forEach
            }
            var apk: File? = null
            var submitted = false
            try {
                apk = SelfUpdateRepository.downloadAndVerify(context, release, repositoryBaseUrl)
                SelfUpdatePackageInstaller.verifyArchiveIdentity(context, apk, release, packageName)
                SelfUpdatePackageInstaller.submit(context, packageName, release, apk)
                submitted = true
                attemptStore.recordSubmitted(release.versionCode)
                CaptureLog.forContext(context).record(
                    "DO_CURATED_UPDATE_SUBMITTED",
                    "Submitted curated package $packageName version ${release.versionCode}",
                )
            } catch (error: IOException) {
                attemptStore.recordFailure(release.versionCode)
                recordFailure(context, packageName, release, error)
            } catch (error: SecurityException) {
                attemptStore.recordFailure(release.versionCode)
                recordFailure(context, packageName, release, error)
            } catch (error: PackageManager.NameNotFoundException) {
                attemptStore.recordFailure(release.versionCode)
                recordFailure(context, packageName, release, error)
            } catch (error: IllegalArgumentException) {
                attemptStore.recordFailure(release.versionCode)
                recordFailure(context, packageName, release, error)
            } catch (error: IllegalStateException) {
                attemptStore.recordFailure(release.versionCode)
                recordFailure(context, packageName, release, error)
            } finally {
                if (!submitted) apk?.delete()
            }
        }
    }

    private fun recordRefused(
        context: Context,
        packageName: String,
        release: FdroidRelease?,
        reason: String,
    ) {
        Log.w(TAG, "curated package update refused: $packageName ($reason)")
        runCatching {
            CaptureLog.forContext(context).record(
                "DO_CURATED_UPDATE_BLOCKED",
                "package=$packageName version=${release?.versionCode ?: "none"} reason=$reason",
            )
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
