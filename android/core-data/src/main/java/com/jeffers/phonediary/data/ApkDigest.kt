package com.jeffers.phonediary.data

import java.io.File
import java.security.MessageDigest

/**
 * The SHA-256 of a running APK, reported to the family's portal (W12-02G, link 6).
 *
 * The parent pins the hashes of the builds she approved inside the signed policy
 * (`package_release_gates`). This phone reports the hash of the APK it is actually running,
 * and the offline verifiers compare the two: a phone running anything else shows as a
 * mismatch rather than quietly looking like the approved build.
 *
 * Only 64 lower-case hex digits are a digest; anything else (a missing file, a read error,
 * a malformed value) is null so the server drops it and the verifier reports "unverified"
 * instead of a match nobody can stand behind.
 */
object ApkDigest {
    private const val HEX = "0123456789abcdef"
    private val SHA256 = Regex("[0-9a-f]{64}")
    private const val BUFFER_BYTES = 64 * 1024

    /** @param bytes the whole file, in memory — for tests and small fixtures. */
    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return out.toString()
    }

    /**
     * The digest of [file], streamed so a 40 MB APK never sits in memory, or null when it
     * cannot be read or does not hash to a 64-hex string.
     */
    fun sha256(file: File): String? =
        runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { stream ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val bytes = digest.digest()
            val out = StringBuilder(bytes.size * 2)
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
            }
            out.toString()
        }.getOrNull()?.takeIf(SHA256::matches)

    /**
     * Whether the running digest is one of the pinned hashes: true = approved, false = not
     * approved, null = nothing to compare (no reported digest or no pinned gate).
     */
    fun matchesPinned(
        running: String,
        pinned: Collection<String>,
    ): Boolean? {
        val normal = running.trim().lowercase()
        if (!SHA256.matches(normal)) return null
        val approved = pinned.map { it.trim().lowercase() }.filter(SHA256::matches)
        if (approved.isEmpty()) return null
        return normal in approved
    }
}
