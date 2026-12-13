package com.jeffers.phonediary.update

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Owns verified APK filenames and bounded cleanup of updater cache files.
 *
 * Two shapes here are deliberate (R9-UP-02):
 *
 * - a verified archive keeps a **unique** name. A deterministic `update-<versionCode>.apk` was
 *   one name that a download, a previous attempt and a cleanup pass all wrote, so "the file I
 *   hashed" and "the file I copied" could be different files;
 * - cleanup runs under [lock], the same monitor the installer holds while it stages an archive,
 *   because a sweep that deletes the source mid-copy is the local version of the same race.
 */
internal object SelfUpdateCache {
    private const val PARTIAL_MAX_AGE_MS = 24L * 60 * 60 * 1000
    private const val INDEX_SPOOL_MAX_AGE_MS = 60L * 60 * 1000
    private const val CACHE_DIRECTORY = "fdroid_updates"
    private const val INDEX_DIRECTORY = "fdroid_index"

    /** Held by the installer while staging, and by every sweep. */
    internal val lock = Any()

    internal fun verifiedApkFile(
        directory: File,
        versionCode: Int,
    ): File =
        File(
            directory,
            "update-$versionCode-${UUID.randomUUID().toString().take(8)}.apk",
        )

    internal fun promoteVerifiedApk(
        partFile: File,
        targetFile: File,
    ): File {
        Files.move(
            partFile.toPath(),
            targetFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
        return targetFile
    }

    internal fun isStalePartialDownload(
        fileName: String,
        ageMs: Long,
        maxAgeMs: Long,
    ): Boolean =
        fileName.startsWith("update-") &&
            fileName.endsWith(".apk.part") &&
            ageMs >= maxAgeMs

    internal fun clearStalePartialDownloads(context: Context) {
        val directory = File(context.cacheDir, CACHE_DIRECTORY)
        if (!directory.isDirectory) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            directory.listFiles()?.forEach { file ->
                val age = (now - file.lastModified()).coerceAtLeast(0L)
                val stale = isStalePartialDownload(file.name, age, PARTIAL_MAX_AGE_MS)
                if (file.isFile && file.lastModified() > 0L && stale) {
                    file.delete()
                }
            }
        }
    }

    internal fun clearUpdateCache(context: Context) {
        val directory = File(context.cacheDir, CACHE_DIRECTORY)
        synchronized(lock) {
            directory.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith("update-")) {
                    file.delete()
                }
            }
            clearStaleIndexSpools(context)
        }
    }

    /** `entry.jar` copies are deleted as soon as they are verified; this catches the crashes. */
    private fun clearStaleIndexSpools(context: Context) {
        val directory = File(context.cacheDir, INDEX_DIRECTORY)
        if (!directory.isDirectory) return
        val now = System.currentTimeMillis()
        directory.listFiles()?.forEach { file ->
            val age = (now - file.lastModified()).coerceAtLeast(0L)
            if (file.isFile && file.lastModified() > 0L && age >= INDEX_SPOOL_MAX_AGE_MS) {
                file.delete()
            }
        }
    }
}
