package com.jeffers.phonediary.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import java.io.File

/** Publicly named boundary for the only code path allowed to commit an APK install. */
internal object PackageInstallerBridge {
    fun verifyArchive(
        context: Context,
        apk: File,
        release: FdroidRelease,
    ) {
        requirePolicyAllowsInstall(context)
        SelfUpdatePackageInstaller.verifyArchiveIdentity(context, apk, release)
    }

    fun submit(
        context: Context,
        release: FdroidRelease,
        apk: File,
    ) {
        requirePolicyAllowsInstall(context)
        SelfUpdatePackageInstaller.submit(context, release, apk)
    }

    fun requiredUserAction(isOwner: Boolean): Int = SelfUpdatePackageInstaller.requiredUserAction(isOwner)

    private fun requirePolicyAllowsInstall(context: Context) {
        if (!DeviceOwnerGuard.isOwner(context)) return
        val policy =
            PolicyStore(context)
                .load()
                ?.let { ManagedDevicePolicy.fromBody(it.body) }
                ?: ManagedDevicePolicy()
        check(policy.autoUpdate) { "managed updates are disabled by policy" }
        check(SelfUpdatePolicy.repositoryBaseUrl(policy) != null) {
            "managed update repository is not trusted"
        }
        check(SelfUpdatePolicy.allowsPackage(policy, BuildConfig.APPLICATION_ID)) {
            "managed package is not allowlisted"
        }
    }
}

/** Explicit receiver used by PackageInstaller's mutable status PendingIntent. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        SelfUpdateInstallReceiver().onReceive(context, intent)
    }
}
