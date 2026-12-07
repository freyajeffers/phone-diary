package com.jeffers.phonediary.db

import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom

/**
 * Overwrites a file with random bytes, then zeroes, then deletes it.
 *
 * Deleting a file only removes its directory entry. On flash the blocks may be copied
 * again by wear levelling, so this cannot promise the bytes are physically gone — but it
 * removes what a filesystem-level recovery would find, which is the difference between
 * "the JSON file was deleted" and "the plaintext is no longer in the file that held it".
 * The two passes are the order that matters: random first, so the plaintext is not merely
 * covered by a zero run a tool could distinguish from an untouched block.
 */
object SecureErase {
    private const val TAG = "PD_ERASE"
    private const val CHUNK = 8 * 1024

    /** @return true when the file no longer exists afterwards. */
    fun erase(file: File): Boolean {
        if (!file.exists()) return true
        val length = file.length()
        if (length > 0) {
            runCatching { overwrite(file, length) }
                .onFailure { Log.w(TAG, "could not overwrite ${file.name} before deleting it", it) }
        }
        val deleted = file.delete()
        if (!deleted && file.exists()) Log.w(TAG, "could not delete ${file.name}")
        return !file.exists()
    }

    private fun overwrite(
        file: File,
        length: Long,
    ) {
        RandomAccessFile(file, "rws").use { handle ->
            writePattern(handle, length, random = true)
            writePattern(handle, length, random = false)
            handle.fd.sync()
        }
    }

    private fun writePattern(
        handle: RandomAccessFile,
        length: Long,
        random: Boolean,
    ) {
        val buffer = ByteArray(CHUNK)
        val generator = if (random) SecureRandom() else null
        handle.seek(0)
        var remaining = length
        while (remaining > 0) {
            val size = minOf(remaining, CHUNK.toLong()).toInt()
            if (generator != null) generator.nextBytes(buffer) else buffer.fill(0)
            handle.write(buffer, 0, size)
            remaining -= size
        }
    }
}
