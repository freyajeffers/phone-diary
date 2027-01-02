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

/**
 * Installs a verified archive into a PackageInstaller session without ever trusting a file.
 *
 * The gate the audit found (R9-UP-02) was a window, not a check: the updater hashed the
 * downloaded APK, closed it, then reopened the same path and copied it into the session. Between
 * the two opens the path is just a name in a cache directory — any process that can write it, or
 * a second updater pass, or a cleanup worker, could put different bytes there and the session
 * would install them while the hash still read clean.
 *
 * The fix is to stop hashing *files* and start hashing *the bytes that are being staged*: the
 * digest is computed from the same buffer that is written into `Session.openWrite()`, the length
 * is counted as it is written, and both are compared to the signed index before `commit()` is
 * called. The staged archive is then read back out of the session and hashed a second time, so
 * the identity checks (`packageName`, `versionCode`, signer) run against the bytes that will be
 * installed rather than against a copy on disk.
 */
internal object SelfUpdatePackageInstaller {
    fun verifyArchiveIdentity(
        context: Context,
        apk: File,
        release: FdroidRelease,
    ) = verifyArchiveIdentity(context, apk, release, BuildConfig.APPLICATION_ID)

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
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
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
        // One signer, and it is ours. `.any{}` used to accept an APK that carried our
        // certificate alongside somebody else's, which is a different archive than the one the
        // repository published.
        requireSecurity(
            archiveSigners.size == 1 && release.signerDigests.any { it.equals(archiveSigners.first(), true) },
            "downloaded APK is not signed by exactly the F-Droid index signer",
        )
        requireSecurity(
            FdroidIndexVerifier.verifySigner(expectedPackageName, archiveSigners),
            "downloaded APK signing certificate is not pinned to the repository release key",
        )

        val installed =
            runCatching {
                packageManager.getPackageInfo(
                    expectedPackageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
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

    /**
     * Refuses a candidate that is signed with a weaker scheme than the package already on the
     * phone (R9-UP-01).
     *
     * The repository's releases are v2 today, so requiring v3 outright would refuse the very
     * update that first carries it. Forbidding a *downgrade* has no such bootstrapping problem
     * and closes the same hole: once a phone runs a v3-signed build, nothing signed only with v2
     * can replace it, because v3 is where the rotation lineage lives.
     */
    internal fun selectSchemeVerdict(
        installed: ApkSignatureBlocks.Blocks?,
        candidate: ApkSignatureBlocks.Blocks?,
    ): String? {
        if (candidate == null || !candidate.v2) return "candidate_apk_unsigned_or_v1_only"
        if (installed != null && installed.v3 && !candidate.v3) return "signature_scheme_downgrade"
        return null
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

    fun submit(
        context: Context,
        packageName: String,
        release: FdroidRelease,
        apk: File,
    ) {
        val installedVersionCode =
            runCatching {
                context.packageManager
                    .getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
                    .longVersionCode
            }.getOrDefault(0L)
        UpdateInstallPolicy.requireAllowed(context, packageName, release, installedVersionCode)
        check(FdroidIndexVerifier.verifyIndexEntry(release, packageName, installedVersionCode)) {
            "F-Droid release metadata is not trusted"
        }
        // The gate runs on the exact bytes that are about to be committed: the APK digest comes
        // from staging (the bytes written into the session), and the index/entry-jar origin is
        // carried by the release from the verified fetch. A submission with no proof, or with a
        // proof that fails any gate, is refused here and the session is abandoned.
        val evidence =
            PackageReleaseGates.Evidence(
                packageName = packageName,
                release = release,
                installedVersionCode = installedVersionCode,
                indexBytes = release.indexBytes,
                entryJar = release.entryJar,
                stagedSha256 = "", // replaced by the digest staging computed
                proof = release.proof,
                highestAcceptedIndexTimestamp = IndexFreshness(context).highestTimestamp(),
                nowEpochMillis = System.currentTimeMillis(),
            )

        val isOwner = DeviceOwnerGuard.isOwner(context)
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(release.size)
        params.setRequireUserAction(requiredUserAction(isOwner))
        if (isOwner) {
            params.setInstallReason(PackageManager.INSTALL_REASON_POLICY)
        }

        val sessionId = packageInstaller.createSession(params)
        var committed = false
        try {
            val session = packageInstaller.openSession(sessionId)
            try {
                val staged = SessionStaging.stageSession(session, apk, release)
                SessionStaging.verifyStagedArchive(context, session, packageName, release)
                val gated = evidence.copy(stagedSha256 = staged.sha256)
                val audit =
                    PackageReleaseAudit.auditor(
                        context = context,
                        packageName = packageName,
                        versionCode = release.versionCode,
                        sha256 = release.sha256,
                        stagedSha256 = staged.sha256,
                    )
                val evaluation = PackageReleaseGates.evaluate(gated, audit)
                PackageReleaseAudit.recordOutcome(
                    context = context,
                    packageName = packageName,
                    versionCode = release.versionCode,
                    sha256 = release.sha256,
                    stagedSha256 = staged.sha256,
                    evaluation = evaluation,
                )
                val failure = evaluation.failure
                if (failure != null) {
                    throw SecurityException(
                        "package release gate ${failure.gate.name.lowercase()} failed: ${failure.reason}",
                    )
                }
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

    internal fun verifySchemeNotWeaker(
        context: Context,
        packageName: String,
        apk: File,
    ) {
        val installed =
            runCatching {
                context.packageManager
                    .getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
                    .applicationInfo
                    ?.sourceDir
                    ?.let(::File)
                    ?.let(ApkSignatureBlocks::read)
            }.getOrNull()
        val reason = selectSchemeVerdict(installed, ApkSignatureBlocks.read(apk))
        requireSecurity(reason == null, reason ?: "")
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
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(
            context,
            installCallbackRequestCode(sessionId),
            intent,
            flags,
        )
    }

    internal fun installCallbackRequestCode(sessionId: Int): Int = sessionId

    /**
     * The signing certificates the archive on disk actually carries.
     *
     * Read from the file rather than from the index, because the question the release gate asks
     * after the download is "what did we get", not "what were we promised". `getPackageArchiveInfo`
     * is the same reader Android uses to decide whether an update may replace an installed
     * package, so a disagreement here is one the platform would honour.
     */
    internal fun archiveSignerDigests(
        context: Context,
        apk: File,
    ): Set<String>? =
        runCatching {
            context.packageManager.getPackageArchiveInfo(
                apk.path,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        }.getOrNull()?.let(::signingCertificateDigests)
}
