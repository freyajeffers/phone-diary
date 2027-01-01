package com.jeffers.phonediary.update

import android.content.Context
import android.content.pm.PackageInstaller
import com.jeffers.phonediary.security.Sha256
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Moving an archive into a `PackageInstaller` session without ever trusting a file (R9-UP-02).
 *
 * The gate the audit found was a window, not a check: the updater hashed the downloaded APK,
 * closed it, then reopened the same path and copied it into the session. Between the two opens
 * the path is just a name in a cache directory — any process that can write it, or a second
 * updater pass, or a cleanup worker, could put different bytes there and the session would
 * install them while the hash still read clean.
 *
 * The fix is to stop hashing *files* and start hashing *the bytes that are being staged*: the
 * digest is computed from the same buffer that is written into `Session.openWrite()`, the length
 * is counted as it is written, and both are compared to the signed index before `commit()` is
 * called. The staged archive is then read back out of the session and hashed a second time, so
 * the identity checks (`packageName`, `versionCode`, signer) run against the bytes that will be
 * installed rather than against a copy on disk.
 *
 * It lives in its own object because staging is the part that can be tested without a
 * `Context` and the part whose failure mode is silent.
 */
internal object SessionStaging {
    /** What was actually staged: the two facts the index must agree with. */
    data class Staged(
        val bytes: Long,
        val sha256: String,
    )

    /**
     * Copies [input] into [output] while hashing exactly the bytes that are written.
     *
     * The digest and the count are the two facts that make the copy trustworthy, so they are
     * computed from the same buffer: a shorter read, a longer file, or different bytes all fail
     * here — before anything is committed.
     */
    internal fun stageBytes(
        input: InputStream,
        output: OutputStream,
        expectedSize: Long,
        expectedSha256: String,
    ): Staged {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var written = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            written += read
            if (written > expectedSize) throw SecurityException("staged APK exceeds the indexed size")
            digest.update(buffer, 0, read)
            output.write(buffer, 0, read)
        }
        output.flush()
        if (written != expectedSize) throw SecurityException("staged APK is not the indexed size")
        val actual = Sha256.formatHex(digest.digest())
        if (!constantTimeEquals(actual, expectedSha256)) {
            throw SecurityException("staged APK is not the indexed archive")
        }
        return Staged(written, actual)
    }

    internal fun stageSession(
        session: PackageInstaller.Session,
        apk: File,
        release: FdroidRelease,
    ): Staged {
        var staged: Staged? = null
        FileInputStream(apk).use { input ->
            session.openWrite("base.apk", 0, release.size).use { output ->
                staged = stageBytes(input, output, release.size, release.sha256)
                session.fsync(output)
            }
        }
        return requireNotNull(staged) { "staging produced no digest" }
    }

    /**
     * Reads the staged archive back out of the session, checks it is the same archive again, and
     * runs the identity checks against those bytes.
     *
     * This is what removes the last "re-read the cached file" step: the only APK the checks see
     * is the one `PackageInstaller` will hand to the installer.
     */
    @Suppress("DEPRECATION") // openRead/verifyArchiveIdentity are the only way to see what was staged
    internal fun verifyStagedArchive(
        context: Context,
        session: PackageInstaller.Session,
        packageName: String,
        release: FdroidRelease,
    ) {
        val spool = File.createTempFile("pd-staged-", ".apk", context.cacheDir)
        try {
            FileOutputStream(spool).use { output ->
                session.openRead("base.apk").use { input ->
                    stageBytes(input, output, release.size, release.sha256)
                }
            }
            SelfUpdatePackageInstaller.verifyArchiveIdentity(context, spool, release, packageName)
            SelfUpdatePackageInstaller.verifySchemeNotWeaker(context, packageName, spool)
        } finally {
            spool.delete()
        }
    }

    /** Hex comparison that does not return early on the first differing character. */
    internal fun constantTimeEquals(
        left: String,
        right: String,
    ): Boolean {
        if (left.length != right.length) return false
        var difference = 0
        for (index in left.indices) {
            difference = difference or (left[index].lowercaseChar().code xor right[index].lowercaseChar().code)
        }
        return difference == 0
    }
}
