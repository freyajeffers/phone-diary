package com.jeffers.phonediary.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File

/** Publicly named boundary for the only code path allowed to commit an APK install. */
object PackageInstallerBridge {
    fun verifyArchive(
        context: Context,
        apk: File,
        release: FdroidRelease,
    ) {
        SelfUpdatePackageInstaller.verifyArchiveIdentity(context, apk, release)
    }

    fun submit(
        context: Context,
        release: FdroidRelease,
        apk: File,
    ) {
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
