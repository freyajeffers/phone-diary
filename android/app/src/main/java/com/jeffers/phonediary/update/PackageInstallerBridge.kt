package com.jeffers.phonediary.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.jeffers.phonediary.BuildConfig
import java.io.File

/** Publicly named boundary for the only code path allowed to commit an APK install. */
internal object PackageInstallerBridge {
    fun installVerified(
        context: Context,
        release: FdroidRelease,
        apk: File,
    ) {
        val packageName = BuildConfig.APPLICATION_ID
        val installedVersionCode =
            context.packageManager
                .getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                ).longVersionCode
        UpdateInstallPolicy.requireAllowed(context, packageName, release, installedVersionCode)
        check(FdroidIndexVerifier.verifyIndexEntry(release, packageName, installedVersionCode)) {
            "F-Droid release metadata is not trusted"
        }
        SelfUpdatePackageInstaller.submit(context, release, apk)
    }

    fun requiredUserAction(isOwner: Boolean): Int = SelfUpdatePackageInstaller.requiredUserAction(isOwner)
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
