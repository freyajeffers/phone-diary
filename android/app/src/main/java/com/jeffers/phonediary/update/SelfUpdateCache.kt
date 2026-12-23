package com.jeffers.phonediary.update

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Owns verified APK filenames and bounded cleanup of updater scratch files.
 *
 * Four shapes here are deliberate.
 *
 * **Every scratch file is namespaced by app, channel and version** (R12-AN-04). The filename
 * used to be `update-<versionCode>.apk`, and a versionCode is not an identity: F-Droid
 * versionCodes are `YYYYMMDDNN` across every app in the repository, so two apps published on
 * the same day collide by construction. The directory is
 * `updates/<package>/<channel>/<versionCode>/`, the channel being the repository the archive
 * came from ([SelfUpdateChannel]), and the file carries a prefix of the archive's own SHA-256,
 * so "the file I hashed" and "the file I copied" can only ever be the same bytes, and an
 * artifact staged for one channel or one version is never even looked at by another.
 *
 * **The tree lives in `noBackupFilesDir`.** `cacheDir` is the one directory the platform
 * deletes when the phone is short of space, and it is never backed up either — but a staged
 * APK that the system reclaimed between the download and the install is a silent failure,
 * whereas files this app owns are only deleted by this app.
 *
 * **Scratch is swept on two age rules, never on "delete the tree".** An interrupted partial is
 * useless after a day; a verified archive is only ever read again by the cleanup worker that
 * deletes it (the installer session copies it once and commits its own bytes), so a week-old
 * one is dead weight. Anything younger is left alone: a sweep that deletes the source of a
 * copy in progress is the local version of a TOCTOU race (R9-UP-02). The write itself lives in
 * [SelfUpdateArchive].
 *
 * **Cleanup runs under [lock]**, the same monitor the download holds while it writes and
 * promotes an archive, so the sweep and the copy cannot overlap.
 */
internal object SelfUpdateCache {
    private const val PARTIAL_MAX_AGE_MS = 24L * 60 * 60 * 1000
    private const val VERIFIED_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val INDEX_SPOOL_MAX_AGE_MS = 60L * 60 * 1000
    internal const val UPDATES_DIRECTORY = "updates"

    /** Where the pre-R12-AN-04 build put its archives, swept and migrated away from. */
    internal const val LEGACY_CACHE_DIRECTORY = "fdroid_updates"

    /** `entry.jar` copies live here; the sweep and the spool read the same name. */
    const val INDEX_SPOOL_DIRECTORY = "fdroid_index"

    /** Long enough to identify the file, short enough to stay a filename. */
    private const val SHA_PREFIX_LENGTH = 16

    /** Held by the installer while staging, and by every sweep. */
    internal val lock = Any()

    /**
     * Where one app's one version on one channel is staged:
     * `updates/<package>/<channel>/<versionCode>/`.
     *
     * A package name or channel this build did not expect is still a name: it is reduced to
     * the characters a path segment may contain, and anything else becomes a marker, because
     * a path segment built from an index entry must not be able to leave the tree.
     */
    internal fun updateDirectory(
        context: Context,
        packageName: String,
        channel: String,
        versionCode: Int,
    ): File =
        updateDirectory(
            File(context.noBackupFilesDir, UPDATES_DIRECTORY),
            packageName,
            channel,
            versionCode,
        )

    /**
     * The same path, from a base directory: the shape the tests can check without a
     * `Context`, because the three things that matter (the package, the channel and the
     * version) are decided here and not by the platform.
     */
    internal fun updateDirectory(
        base: File,
        packageName: String,
        channel: String,
        versionCode: Int,
    ): File = File(File(File(base, packageSegment(packageName)), packageSegment(channel)), versionCode.toString())

    /** The staged archive's own name: the start of its digest, so the name is the content. */
    internal fun verifiedApkFile(
        directory: File,
        sha256: String,
    ): File = File(directory, "${sha256.lowercase().take(SHA_PREFIX_LENGTH)}.apk")

    internal fun newPartialFile(directory: File): File = File.createTempFile("partial-", PARTIAL_SUFFIX, directory)

    internal fun promoteVerifiedApk(
        partFile: File,
        targetFile: File,
    ): File {
        Files.move(
            partFile.toPath(),
            targetFile.toPath(),
            ATOMIC_MOVE,
            REPLACE_EXISTING,
        )
        return targetFile
    }

    /** True for a download that was interrupted and is old enough to stop mattering. */
    internal fun isStalePartialDownload(
        fileName: String,
        ageMs: Long,
        maxAgeMs: Long,
    ): Boolean = fileName.endsWith(PARTIAL_SUFFIX) && ageMs >= maxAgeMs

    /**
     * True for a verified archive nothing can still be waiting for.
     *
     * A staged archive is read exactly once, by the installer session that copies it into
     * `PackageInstaller`, and the session's own bytes are what get installed. So an archive
     * older than a week is a leftover from an attempt that ended some other way, and keeping
     * it only grows the tree.
     */
    internal fun isStaleVerifiedArchive(
        fileName: String,
        ageMs: Long,
        maxAgeMs: Long,
    ): Boolean = fileName.endsWith(VERIFIED_SUFFIX) && ageMs >= maxAgeMs

    /**
     * Deletes interrupted downloads and abandoned archives anywhere in the tree, and the
     * legacy directory's too.
     */
    internal fun clearStalePartialDownloads(context: Context) {
        synchronized(lock) {
            sweep(File(context.noBackupFilesDir, UPDATES_DIRECTORY)) { file, age ->
                isStalePartialDownload(file.name, age, PARTIAL_MAX_AGE_MS) ||
                    isStaleVerifiedArchive(file.name, age, VERIFIED_MAX_AGE_MS)
            }
            // Archives left by the previous build are in cacheDir, where nothing writes any
            // more. They are deleted on the same age rule as a partial: an install started by
            // the old build a minute ago still has its file.
            sweep(File(context.cacheDir, LEGACY_CACHE_DIRECTORY)) { file, age ->
                (file.name.startsWith("update-") || file.name.endsWith(PARTIAL_SUFFIX)) &&
                    age >= PARTIAL_MAX_AGE_MS
            }
        }
    }

    /**
     * Deletes every staged archive and the index spools. Called after this app replaced
     * itself: the session that installs an archive is over by then, so nothing can still be
     * reading one.
     */
    internal fun clearUpdateCache(context: Context) {
        synchronized(lock) {
            File(context.noBackupFilesDir, UPDATES_DIRECTORY).deleteRecursively()
            File(context.cacheDir, LEGACY_CACHE_DIRECTORY).listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith("update-")) file.delete()
            }
            clearStaleIndexSpools(context)
        }
    }

    /** `entry.jar` copies are deleted as soon as they are verified; this catches the crashes. */
    private fun clearStaleIndexSpools(context: Context) {
        sweep(File(context.cacheDir, INDEX_SPOOL_DIRECTORY)) { _, age -> age >= INDEX_SPOOL_MAX_AGE_MS }
    }

    /**
     * Applies [stale] to every file under [directory] and removes the directories it emptied.
     */
    private fun sweep(
        directory: File,
        stale: (File, Long) -> Boolean,
    ) {
        if (!directory.isDirectory) return
        val now = System.currentTimeMillis()
        directory.walkTopDown().toList().forEach { file ->
            if (!file.isFile || file.lastModified() <= 0L) return@forEach
            val age = now - file.lastModified()
            if (stale(file, age)) file.delete()
        }
        pruneEmptyDirectories(directory)
    }

    private const val PARTIAL_SUFFIX = ".apk.part"
    private const val VERIFIED_SUFFIX = ".apk"
}

private const val UNKNOWN_PACKAGE = "unknown"

/**
 * Removes the version directories a sweep emptied.
 *
 * `deleteRecursively` would take the whole tree — including a version another worker is
 * staging into. Empty directories are the only thing a sweep may remove, and only after
 * the files inside it were judged stale.
 */
private fun pruneEmptyDirectories(directory: File) {
    if (!directory.isDirectory) return
    directory.listFiles()?.forEach { child ->
        if (child.isDirectory) {
            pruneEmptyDirectories(child)
            if (child.listFiles()?.isEmpty() == true) child.delete()
        }
    }
}

private fun packageSegment(packageName: String): String {
    val cleaned = packageName.trim()
    val safe = cleaned.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
    return if (cleaned.isNotEmpty() && safe && cleaned != "." && cleaned != "..") cleaned else UNKNOWN_PACKAGE
}
