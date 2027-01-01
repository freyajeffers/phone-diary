package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.security.DeviceKeyVault
import com.jeffers.phonediary.security.VaultDomains
import java.io.File
import java.security.MessageDigest

/**
 * Bounded on-device cache of low-resolution WebP screenshots awaiting upload to
 * Supabase Storage. Files are sealed at rest with the device's Android Keystore
 * AEAD key ([DeviceKeyVault]), keyed by event UUID, and deleted immediately after
 * upload or evicted oldest-first once the file count or byte budget is reached.
 */
class ScreenScreenshotStore(
    private val directory: File,
    private val maxFiles: Int = MAX_CACHED_FILES,
    private val maxTotalBytes: Long = MAX_CACHED_BYTES,
    private val sealBytes: (ByteArray, String) -> String = DeviceKeyVault::seal,
    private val openBytes: (String, String) -> ByteArray = { value, domain ->
        DeviceKeyVault.openTagged(value, domain).plaintext
    },
    private val keystoreAvailable: () -> Boolean = DeviceKeyVault::isAvailable,
) {
    constructor(context: Context) : this(File(context.filesDir, DIR_NAME))

    data class StoredScreenshot(
        val eventId: String,
        val file: File,
        val width: Int,
        val height: Int,
        val sha256: String,
    )

    fun save(
        eventId: String,
        webpBytes: ByteArray,
        width: Int,
        height: Int,
    ): StoredScreenshot? {
        if (!UUID_PATTERN.matches(eventId) || webpBytes.isEmpty() || webpBytes.size > MAX_SINGLE_BYTES) {
            return null
        }
        if (width <= 0 || height <= 0) return null
        if (!keystoreAvailable()) return null
        if (!directory.exists() && !directory.mkdirs()) return null
        val sealed =
            runCatching { sealBytes(webpBytes, VaultDomains.SCREEN_SCREENSHOT) }
                .getOrNull()
                ?: return null
        val target = fileFor(eventId)
        val tmp = File(directory, "$eventId.webp.tmp")
        tmp.writeText(sealed, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            return null
        }
        prune()
        return StoredScreenshot(
            eventId = eventId,
            file = target,
            width = width,
            height = height,
            sha256 = sha256Hex(webpBytes),
        )
    }

    fun readBytes(eventId: String): ByteArray? {
        if (!UUID_PATTERN.matches(eventId)) return null
        val file = fileFor(eventId)
        if (!file.isFile) return null
        return runCatching {
            val encoded = file.readText(Charsets.UTF_8)
            openBytes(encoded, VaultDomains.SCREEN_SCREENSHOT)
        }.getOrNull()
    }

    fun isOlderThan(
        eventId: String,
        minAgeMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!UUID_PATTERN.matches(eventId)) return false
        val file = fileFor(eventId)
        if (!file.isFile) return false
        return nowMs - file.lastModified() >= minAgeMs
    }

    fun delete(eventId: String): Boolean {
        if (!UUID_PATTERN.matches(eventId)) return false
        val file = fileFor(eventId)
        return !file.exists() || file.delete()
    }

    /**
     * Erases all locally cached screenshots so a household transfer cannot upload
     * the previous family's queued captures under the new enrollment.
     */
    fun clear() {
        val files =
            directory.listFiles { f ->
                f.isFile && (f.name.endsWith(".webp") || f.name.endsWith(".webp.tmp"))
            } ?: return
        for (file in files) {
            if (!file.delete() && file.exists()) {
                throw IllegalStateException("could not delete cached screenshot ${file.name}")
            }
        }
    }

    fun listPendingEventIds(): List<String> {
        val files =
            directory
                .listFiles { f -> f.isFile && f.name.endsWith(".webp") }
                ?.sortedBy { it.lastModified() }
                ?: return emptyList()
        return files
            .map { it.name.removeSuffix(".webp") }
            .filter { UUID_PATTERN.matches(it) }
    }

    private fun fileFor(eventId: String): File = File(directory, "$eventId.webp")

    private fun prune() {
        val files =
            directory
                .listFiles { f -> f.isFile && f.name.endsWith(".webp") }
                ?.sortedBy { it.lastModified() }
                ?: return
        var count = files.size
        var totalBytes = files.sumOf { it.length() }
        for (file in files) {
            if (count <= maxFiles && totalBytes <= maxTotalBytes) break
            val size = file.length()
            if (file.delete()) {
                count--
                totalBytes -= size
            }
        }
    }

    companion object {
        const val DIR_NAME = "screen_screenshots"
        const val MAX_WIDTH_PX = 480
        const val WEBP_QUALITY = 55
        const val MAX_SINGLE_BYTES = 262_144
        const val MAX_CACHED_FILES = 20
        const val MAX_CACHED_BYTES = 2L * 1024L * 1024L
        private val UUID_PATTERN =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        fun storageObjectPath(
            familyId: String,
            deviceId: String,
            eventId: String,
        ): String? {
            if (!UUID_PATTERN.matches(familyId) || !UUID_PATTERN.matches(deviceId) || !UUID_PATTERN.matches(eventId)) {
                return null
            }
            return "${familyId.lowercase()}/${deviceId.lowercase()}/${eventId.lowercase()}.webp"
        }

        fun scaledDimensions(
            srcWidth: Int,
            srcHeight: Int,
            maxWidth: Int = MAX_WIDTH_PX,
        ): Pair<Int, Int> {
            require(srcWidth > 0 && srcHeight > 0 && maxWidth > 0) { "dimensions must be positive" }
            if (srcWidth <= maxWidth) return srcWidth to srcHeight
            val ratio = maxWidth.toDouble() / srcWidth.toDouble()
            val scaledHeight = (srcHeight * ratio).toInt().coerceAtLeast(1)
            return maxWidth to scaledHeight
        }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
