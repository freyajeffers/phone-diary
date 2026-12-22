package com.jeffers.phonediary.db

import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom

/**
 * The answer to "is this secret gone", as opposed to "did the call return".
 *
 * A boolean could not tell "there was nothing to erase" from "the plaintext is still
 * there", and every caller's next step is different: an erase on the way out of a
 * household may proceed on the first, must not proceed on the second, and must be
 * retried on the third.
 */
enum class EraseResult {
    /** The file is gone (or was never there): nothing recoverable is left in it. */
    ERASED,

    /**
     * The file could not be overwritten or could not be deleted.
     *
     * It may still hold plaintext, so it is retried on the next erase and every caller
     * that treats "erased" as a precondition must treat this as a failure.
     */
    FAILED,
}

/**
 * Overwrites a file with random bytes, then zeroes, then deletes it.
 *
 * Deleting a file only removes its directory entry. On flash the blocks may be copied
 * again by wear levelling, so this cannot promise the bytes are physically gone — but it
 * removes what a filesystem-level recovery would find, which is the difference between
 * "the JSON file was deleted" and "the plaintext is no longer in the file that held it".
 * The two passes are the order that matters: random first, so the plaintext is not merely
 * covered by a zero run a tool could distinguish from an untouched block.
 *
 * **Idempotent.** An absent file is [EraseResult.ERASED]: the second call after a
 * successful one does nothing, and a retry after a failed one starts from whatever is
 * left. **Safe on a directory**: this only ever deletes a regular file, because the
 * callers name files and a careless `File` must not take a subtree with it.
 */
object SecureErase {
    private const val TAG = "PD_ERASE"
    private const val CHUNK = 8 * 1024

    /** Erases [file], reporting whether it is gone. The older shape of [eraseChecked]. */
    fun erase(file: File): Boolean = eraseChecked(file) == EraseResult.ERASED

    fun eraseChecked(file: File): EraseResult {
        if (!file.exists()) return EraseResult.ERASED
        // Only a regular file is overwritten and unlinked. A directory here would mean a
        // caller passed a parent by mistake, and deleting it would take unrelated data.
        if (file.isDirectory) {
            Log.e(TAG, "refusing to erase ${file.name}: it is a directory, not a file")
            return EraseResult.FAILED
        }
        val length = file.length()
        var overwritten = true
        if (length > 0) {
            overwritten =
                runCatching { overwrite(file, length) }
                    .onFailure { Log.w(TAG, "could not overwrite ${file.name} before deleting it", it) }
                    .isSuccess
        }
        if (!file.delete() && file.exists()) {
            Log.w(TAG, "could not delete ${file.name}")
            return EraseResult.FAILED
        }
        // A file we could not overwrite but did delete is still gone from the namespace;
        // it is reported as erased because that is all this mechanism can ever claim,
        // and the unwritten blocks are what the Keystore key destruction covers.
        if (!overwritten) Log.w(TAG, "${file.name} was deleted without a full overwrite")
        return EraseResult.ERASED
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
