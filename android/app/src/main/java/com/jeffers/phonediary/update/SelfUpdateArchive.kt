package com.jeffers.phonediary.update

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/**
 * Writes a downloaded archive into the updater's cache without ever trusting it (R12-AN-04).
 *
 * [SelfUpdateCache] owns the names; this owns the bytes that go into them. The two are
 * separate objects because the write is the half with a failure mode that is silent: a
 * download that fails its digest check and is left on disk under the verified name would be
 * read by the next attempt as "already staged".
 */
internal object SelfUpdateArchive {
    /**
     * Writes [input] into [directory] while hashing it, and promotes it to its digest-named
     * file only when the bytes are exactly the expected ones.
     *
     * The archive is never trusted because a connection said so: the size and digest are
     * checked against the same buffer that is written, and a mismatch throws before anything
     * is renamed into place. Both the partial and the promoted name are deleted on the way
     * out, so a tampered download cannot be read later as a verified archive.
     */
    internal fun stageVerifiedArchive(
        directory: File,
        input: InputStream,
        expectedSize: Long,
        expectedSha256: String,
    ): File {
        val temporary = SelfUpdateCache.newPartialFile(directory)
        val target = SelfUpdateCache.verifiedApkFile(directory, expectedSha256)
        var verified = false
        try {
            restrictToOwner(temporary)
            FileOutputStream(temporary).use { output ->
                SessionStaging.stageBytes(
                    input = input,
                    output = output,
                    expectedSize = expectedSize,
                    expectedSha256 = expectedSha256,
                )
                output.fd.sync()
            }
            // The digest was computed over the same bytes written above; do not reopen the
            // temporary file for a second verification pass before promotion.
            val promoted = SelfUpdateCache.promoteVerifiedApk(temporary, target)
            restrictToOwner(promoted)
            verified = true
            return promoted
        } finally {
            if (!verified) {
                temporary.delete()
                target.delete()
            }
        }
    }

    /**
     * Owner read/write and nothing else.
     *
     * The updater's scratch holds an installable archive of this app, so it is worth no more
     * than the process that can write it. POSIX is the normal case; the `File` fallbacks are
     * for the platforms that do not answer it.
     */
    internal fun restrictToOwner(file: File): File {
        val ownerPermissions =
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
            )
        runCatching {
            Files.setPosixFilePermissions(file.toPath(), ownerPermissions)
        }.getOrElse {
            check(file.setReadable(false, false)) { "could not clear file read permissions" }
            check(file.setWritable(false, false)) { "could not clear file write permissions" }
            check(file.setExecutable(false, false)) { "could not clear file execute permissions" }
            check(file.setReadable(true, true)) { "could not set owner read permission" }
            check(file.setWritable(true, true)) { "could not set owner write permission" }
        }
        return file
    }
}
