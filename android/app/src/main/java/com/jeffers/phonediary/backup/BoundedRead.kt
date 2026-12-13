package com.jeffers.phonediary.backup

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Reading a stranger's file without trusting how long it is (R12-A2-03).
 *
 * A restore reads a document the person picked, which may be a backup, a truncated download, or
 * a four-gigabyte file renamed to look like one. `readBytes()` sizes itself from the stream — it
 * grows the array until the stream ends — so the size limit in [RestoreFlow.inspect] ran *after*
 * the phone had already held the whole thing in memory. A zip bomb, or simply a wrong file, is
 * then an out-of-memory crash on the one screen where a child is trying to get their diary back.
 *
 * This reads in fixed chunks and refuses the moment the cap is crossed, so the largest array the
 * phone ever allocates is the cap plus one chunk.
 */
object BoundedRead {
    /** One chunk. Small enough that the overshoot past the cap is irrelevant. */
    const val CHUNK_BYTES: Int = 64 * 1024

    /**
     * @param cap the most bytes this read will accept.
     * @throws TooLarge when the stream is longer than [cap] — before the whole file is in
     *   memory, which is the point.
     */
    fun read(
        input: InputStream,
        cap: Int,
    ): ByteArray {
        val buffer = ByteArrayOutputStream(minOf(cap, CHUNK_BYTES))
        val chunk = ByteArray(CHUNK_BYTES)
        var total = 0
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            total += read
            if (total > cap) throw TooLarge()
            buffer.write(chunk, 0, read)
        }
        return buffer.toByteArray()
    }

    /**
     * The file is bigger than a phone backup can be.
     *
     * The same sentence [RestoreFlow.inspect] uses, because this is the same refusal reached
     * earlier: a person should not be able to tell which of the two caught their file.
     */
    class TooLarge : Exception("That file is larger than a phone backup can be.")
}
