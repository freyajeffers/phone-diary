package com.jeffers.phonediary.update

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Owns verified APK filenames and bounded cleanup of updater cache files. */
internal object SelfUpdateCache {
    private const val PARTIAL_MAX_AGE_MS = 24L * 60 * 60 * 1000
    private const val CACHE_DIRECTORY = "fdroid_updates"

    internal fun verifiedApkFile(
        directory: File,
        versionCode: Int,
    ): File = File(directory, "update-$versionCode.apk")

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
        directory.listFiles()?.forEach { file ->
            val age = (now - file.lastModified()).coerceAtLeast(0L)
            if (file.isFile && file.lastModified() > 0L && isStalePartialDownload(file.name, age, PARTIAL_MAX_AGE_MS)) {
                file.delete()
            }
        }
    }

    internal fun clearUpdateCache(context: Context) {
        val directory = File(context.cacheDir, CACHE_DIRECTORY)
        if (!directory.isDirectory) return
        directory.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("update-")) {
                file.delete()
            }
        }
    }
}
