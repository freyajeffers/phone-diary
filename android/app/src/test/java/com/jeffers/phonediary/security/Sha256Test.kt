package com.jeffers.phonediary.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

class Sha256Test {
    @Test
    fun `hex of empty bytes and empty string matches standard SHA-256`() {
        assertEquals(EMPTY_SHA256, Sha256.hex(ByteArray(0)))
        assertEquals(EMPTY_SHA256, Sha256.hex(""))
    }

    @Test
    fun `hex of short bytes and UTF-8 string matches known vectors`() {
        assertEquals(ABC_SHA256, Sha256.hex("abc".toByteArray(Charsets.UTF_8)))
        assertEquals(ABC_SHA256, Sha256.hex("abc"))

        val utf8 = "café 🔒 phone-diary"
        val expected = Sha256.hex(utf8.toByteArray(Charsets.UTF_8))
        assertEquals(expected, Sha256.hex(utf8))
        assertEquals(64, expected.length)
    }

    @Test
    fun `formatHex encodes empty, leading-zero, boundary, and full digest bytes in lowercase`() {
        assertEquals("", Sha256.formatHex(ByteArray(0)))
        assertEquals(
            "000a0f107f80ff",
            Sha256.formatHex(
                byteArrayOf(
                    0x00,
                    0x0a,
                    0x0f,
                    0x10,
                    0x7f,
                    0x80.toByte(),
                    0xff.toByte(),
                ),
            ),
        )
        val rawDigest = MessageDigest.getInstance("SHA-256").digest("abc".toByteArray(Charsets.UTF_8))
        assertEquals(ABC_SHA256, Sha256.formatHex(rawDigest))
    }

    @Test
    fun `hex of InputStream handles empty, short, and multi-buffer inputs without closing stream`() {
        assertEquals(EMPTY_SHA256, Sha256.hex(ByteArrayInputStream(ByteArray(0))))
        assertEquals(ABC_SHA256, Sha256.hex(ByteArrayInputStream("abc".toByteArray(Charsets.UTF_8))))

        val payload = ByteArray(100_000) { i -> ((i * 31 + 17) and 0xff).toByte() }
        val expected = Sha256.hex(payload)

        var closed = false
        val trackingStream =
            object : ByteArrayInputStream(payload) {
                override fun close() {
                    closed = true
                    super.close()
                }
            }

        assertEquals(expected, Sha256.hex(trackingStream, bufferSize = 7))
        assertFalse("Sha256.hex(InputStream) must not close caller's stream", closed)
        assertEquals(expected, Sha256.hex(ByteArrayInputStream(payload)))
    }

    @Test
    fun `hex of InputStream rejects non-positive bufferSize`() {
        assertThrows(IllegalArgumentException::class.java) {
            Sha256.hex(ByteArrayInputStream(ByteArray(0)), bufferSize = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Sha256.hex(ByteArrayInputStream(ByteArray(0)), bufferSize = -1)
        }
    }

    @Test
    fun `hex of File handles empty, short, and multi-buffer files`() {
        val emptyFile = File.createTempFile("sha256-empty-", ".bin")
        val shortFile = File.createTempFile("sha256-short-", ".bin")
        val largeFile = File.createTempFile("sha256-large-", ".bin")
        try {
            assertEquals(EMPTY_SHA256, Sha256.hex(emptyFile))

            shortFile.writeBytes("abc".toByteArray(Charsets.UTF_8))
            assertEquals(ABC_SHA256, Sha256.hex(shortFile))

            val payload = ByteArray(131_072 + 13) { i -> ((i * 19 + 5) and 0xff).toByte() }
            largeFile.writeBytes(payload)
            val expected = Sha256.hex(payload)
            assertEquals(expected, Sha256.hex(largeFile))
            assertEquals(expected, Sha256.hex(largeFile, bufferSize = 64 * 1024))
            assertEquals(expected, Sha256.hex(largeFile, bufferSize = 17))
        } finally {
            emptyFile.delete()
            shortFile.delete()
            largeFile.delete()
        }
    }

    private companion object {
        const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        const val ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }
}
