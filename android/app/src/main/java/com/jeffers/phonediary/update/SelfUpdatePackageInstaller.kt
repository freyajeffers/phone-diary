package com.jeffers.phonediary.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

private const val TAG = "PD_UPDATE"

private fun signingCertificateDigests(info: PackageInfo): Set<String> {
    val signatures =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            info.signatures.orEmpty()
        }
    return signatures.map(::certificateDigest).toSet()
}

private fun certificateDigest(signature: android.content.pm.Signature): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(signature.toByteArray())
        .joinToString("") { byte -> "%02x".format(byte) }

private fun requireArchive(info: PackageInfo?): PackageInfo =
    info ?: throw SecurityException(
        "downloaded file is not a readable APK",
    )

private fun requireSecurity(
    condition: Boolean,
    message: String,
) {
    if (!condition) throw SecurityException(message)
}

internal object SelfUpdatePackageInstaller {
    @Suppress("DEPRECATION")
    fun verifyArchiveIdentity(
        context: Context,
        apk: File,
        release: FdroidRelease,
    ) = verifyArchiveIdentity(context, apk, release, BuildConfig.APPLICATION_ID)

    @Suppress("DEPRECATION")
    fun verifyArchiveIdentity(
        context: Context,
        apk: File,
        release: FdroidRelease,
        expectedPackageName: String,
    ) {
        val packageManager = context.packageManager
        val archive =
            requireArchive(
                packageManager.getPackageArchiveInfo(
                    apk.path,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                ),
            )
        requireSecurity(archive.packageName == expectedPackageName, "downloaded APK package differs")
        requireSecurity(archive.longVersionCode == release.versionCode.toLong(), "downloaded APK versionCode differs")
        requireSecurity(archive.versionName == release.versionName, "downloaded APK versionName differs")

        val archiveSigners = signingCertificateDigests(archive)
        requireSecurity(
            FdroidIndexVerifier.verifySigner(expectedPackageName, release.signerDigests),
            "F-Droid index does not pin the trusted repository release key",
        )
        requireSecurity(
            archiveSigners.any { signer -> release.signerDigests.any { it.equals(signer, ignoreCase = true) } },
            "downloaded APK signer differs from the F-Droid index signer",
        )
        requireSecurity(
            FdroidIndexVerifier.verifySigner(expectedPackageName, archiveSigners),
            "downloaded APK signing certificate is not pinned to the repository release key",
        )

        val installed =
            runCatching {
                packageManager.getPackageInfo(expectedPackageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }.getOrNull()
        if (installed != null) {
            requireSecurity(
                archive.longVersionCode > installed.longVersionCode,
                "downloaded APK is not newer than the installed package",
            )
            requireSecurity(
                signingCertificateDigests(archive) == signingCertificateDigests(installed),
                "downloaded APK signing certificate differs",
            )
        }
    }

    internal fun requiredUserAction(isOwner: Boolean): Int =
        if (isOwner) {
            PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
        } else {
            PackageInstaller.SessionParams.USER_ACTION_REQUIRED
        }

    fun submit(
        context: Context,
        release: FdroidRelease,
        apk: File,
    ) = submit(context, BuildConfig.APPLICATION_ID, release, apk)

    @Suppress("DEPRECATION")
    fun submit(
        context: Context,
        packageName: String,
        release: FdroidRelease,
        apk: File,
    ) {
        UpdateInstallPolicy.requireAllowed(context, packageName)
        val installedVersionCode =
            runCatching {
                context.packageManager.getPackageInfo(packageName, 0).longVersionCode
            }.getOrDefault(0L)
        check(FdroidIndexVerifier.verifyIndexEntry(release, packageName, installedVersionCode)) {
            "F-Droid release metadata is not trusted"
        }
        check(FdroidUpdateVerifier.matches(apk, release.sha256, release.size)) {
            "downloaded APK does not match the trusted F-Droid release"
        }
        verifyArchiveIdentity(context, apk, release, packageName)
        val isOwner = DeviceOwnerGuard.isOwner(context)
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(apk.length())
        params.setRequireUserAction(requiredUserAction(isOwner))
        if (isOwner) {
            params.setInstallReason(PackageManager.INSTALL_REASON_POLICY)
        }

        val sessionId = packageInstaller.createSession(params)
        var committed = false
        try {
            val session = packageInstaller.openSession(sessionId)
            try {
                writeApk(session, apk)
                session.commit(callback(context, packageName, release, apk, sessionId).intentSender)
                committed = true
            } finally {
                session.close()
            }
        } finally {
            if (!committed) {
                try {
                    packageInstaller.abandonSession(sessionId)
                } catch (error: SecurityException) {
                    Log.w(TAG, "could not abandon failed PackageInstaller session", error)
                }
            }
        }
    }

    private fun callback(
        context: Context,
        packageName: String,
        release: FdroidRelease,
        apk: File,
        sessionId: Int,
    ): PendingIntent {
        val intent =
            Intent(context, InstallResultReceiver::class.java)
                .putExtra(INSTALL_APK_PATH, apk.path)
                .putExtra(INSTALL_VERSION_CODE, release.versionCode)
                .putExtra(INSTALL_PACKAGE_NAME, packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(
            context,
            installCallbackRequestCode(sessionId),
            intent,
            flags,
        )
    }

    internal fun installCallbackRequestCode(sessionId: Int): Int = sessionId

    private fun writeApk(
        session: PackageInstaller.Session,
        apk: File,
    ) {
        FileInputStream(apk).use { input ->
            session.openWrite("base.apk", 0, apk.length()).use { output ->
                input.copyTo(output)
                session.fsync(output)
            }
        }
    }
}
