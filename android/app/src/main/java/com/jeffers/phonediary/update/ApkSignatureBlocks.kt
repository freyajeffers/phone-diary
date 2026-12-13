package com.jeffers.phonediary.update

import java.io.File
import java.io.RandomAccessFile

/**
 * Which APK signature schemes a downloaded archive actually carries (R9-UP-01).
 *
 * "Signed by our key" is checked with `PackageManager.getPackageArchiveInfo`, and on API 33+
 * that is enough to make the platform refuse a mismatched update. It is not enough to make the
 * phone's own gate meaningful: the audit's requirement is *v3*, because v3 is the scheme that
 * carries the signing-certificate rotation lineage and the one an APK published for Android 13+
 * is expected to have. Nothing in the `PackageManager` API says which scheme produced a
 * signature, so the signing block is read directly.
 *
 * The structure is small and documented: immediately before the ZIP central directory, an APK
 * may carry a block of id-value pairs framed by a length before and after it and the magic
 * `APK Sig Block 42`. The v2 pair id is `0x7109871a` and the v3 pair id is `0xf05368c0`.
 */
object ApkSignatureBlocks {
    const val SCHEME_V2_ID: Long = 0x7109871a
    const val SCHEME_V3_ID: Long = 0xf05368c0

    private const val MAGIC = "APK Sig Block 42"
    private const val EOCD_SIGNATURE = 0x06054b50
    private const val EOCD_MIN_BYTES = 22
    private const val MAX_ZIP_COMMENT = 65_535
    private const val BLOCK_FOOTER_BYTES = MAGIC.length + 8

    /** Inside the footer the magic follows its own 8-byte length field. */
    private const val MAGIC_OFFSET = 8

    data class Blocks(
        val v2: Boolean,
        val v3: Boolean,
    )

    /** `null` when the APK carries no signing block at all. */
    fun read(apk: File): Blocks? {
        if (!apk.isFile || apk.length() < EOCD_MIN_BYTES + BLOCK_FOOTER_BYTES) return null
        return RandomAccessFile(apk, "r").use { file -> read(file) }
    }

    private fun read(file: RandomAccessFile): Blocks? {
        val centralDirectoryOffset = centralDirectoryOffset(file) ?: return null
        if (centralDirectoryOffset < BLOCK_FOOTER_BYTES) return null
        val footer = ByteArray(BLOCK_FOOTER_BYTES)
        file.seek(centralDirectoryOffset - BLOCK_FOOTER_BYTES)
        file.readFully(footer)
        if (String(footer, MAGIC_OFFSET, MAGIC.length, Charsets.US_ASCII) != MAGIC) return null

        val blockSize = readLongLe(footer, 0)
        val blockStart = centralDirectoryOffset - (blockSize + 8)
        if (blockSize < 8 || blockStart < 0 || blockStart >= centralDirectoryOffset) return null
        val firstSize = ByteArray(8)
        file.seek(blockStart)
        file.readFully(firstSize)
        if (readLongLe(firstSize, 0) != blockSize) return null

        val payload = ByteArray((centralDirectoryOffset - BLOCK_FOOTER_BYTES - (blockStart + 8)).toInt())
        if (payload.isEmpty()) return Blocks(v2 = false, v3 = false)
        file.seek(blockStart + 8)
        file.readFully(payload)
        return parsePairs(payload)
    }

    /** Locates the ZIP end-of-central-directory record, allowing for a trailing comment. */
    private fun centralDirectoryOffset(file: RandomAccessFile): Long? {
        val length = file.length()
        val window = minOf(length, (EOCD_MIN_BYTES + MAX_ZIP_COMMENT).toLong()).toInt()
        val tail = ByteArray(window)
        file.seek(length - window)
        file.readFully(tail)
        for (offset in window - EOCD_MIN_BYTES downTo 0) {
            if (readIntLe(tail, offset) != EOCD_SIGNATURE) continue
            // The ZIP32 end-of-central-directory record carries the directory offset as a
            // 32-bit field at +16; a ZIP64 archive is not something an APK update ships as.
            val centralDirectory = readIntLe(tail, offset + 16).toLong() and 0xffffffffL
            return if (centralDirectory in 0 until length) centralDirectory else null
        }
        return null
    }

    internal fun parsePairs(payload: ByteArray): Blocks {
        var v2 = false
        var v3 = false
        var cursor = 0
        while (cursor + 8 <= payload.size) {
            val length = readLongLe(payload, cursor)
            val idAt = cursor + 8
            if (length < 4 || length > Int.MAX_VALUE || idAt + length > payload.size) break
            when (readIntLe(payload, idAt).toLong() and 0xffffffffL) {
                SCHEME_V2_ID -> v2 = true
                SCHEME_V3_ID -> v3 = true
            }
            cursor = idAt + length.toInt()
        }
        return Blocks(v2 = v2, v3 = v3)
    }

    private fun readIntLe(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private fun readLongLe(
        bytes: ByteArray,
        offset: Int,
    ): Long = readIntLe(bytes, offset).toLong() and 0xffffffffL or (readIntLe(bytes, offset + 4).toLong() shl 32)
}
