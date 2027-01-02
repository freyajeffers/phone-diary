package com.jeffers.phonediary.security

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * SHA-256 in the one form every lowercase-hex caller in this app wants: 64 lowercase hex digits.
 *
 * A digest is compared as text across sync, backup, policy acceptance, update verification, and
 * exports, so every one-shot and streaming caller shares this single digest and hex formatter.
 */
object Sha256 {
    private const val HEX = "0123456789abcdef"

    fun formatHex(digestBytes: ByteArray): String {
        val out = StringBuilder(digestBytes.size * 2)
        for (byte in digestBytes) {
            val value = byte.toInt() and 0xff
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return out.toString()
    }

    fun hex(bytes: ByteArray): String =
        formatHex(
            MessageDigest
                .getInstance("SHA-256")
                .digest(bytes),
        )

    fun hex(text: String): String = hex(text.toByteArray(Charsets.UTF_8))

    /**
     * Streams [input] in chunks of [bufferSize] bytes without closing it. Callers own the stream
     * lifecycle.
     */
    fun hex(
        input: InputStream,
        bufferSize: Int = DEFAULT_BUFFER_SIZE,
    ): String {
        require(bufferSize > 0) { "bufferSize must be positive" }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(bufferSize)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) digest.update(buffer, 0, read)
        }
        return formatHex(digest.digest())
    }

    fun hex(
        file: File,
        bufferSize: Int = DEFAULT_BUFFER_SIZE,
    ): String = file.inputStream().use { input -> hex(input, bufferSize) }
}
