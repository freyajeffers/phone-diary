package com.jeffers.phonediary.sneakernet

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * The container, held to the portal's bytes.
 *
 * `sneakernet-parity-vectors.json` is read here and by
 * `portal/test/sneakernet-parity.test.mjs`. A bundle written on the phone must open on the
 * portal and the other way round, so both sides must derive the same key from the same
 * passphrase and salt, lay out the same header, and authenticate the same bytes. Changing
 * one side alone fails one of these two tests rather than producing files that quietly do
 * not open.
 */
class SneakernetFormatTest {
    private val vectors: JsonObject = loadVectors()
    private val passphrase = vectors.getValue("passphrase").jsonPrimitive.content
    private val plaintext = vectors.getValue("plaintext").jsonPrimitive.content
    private val salt = hex(vectors.getValue("salt_hex").jsonPrimitive.content)
    private val iv = hex(vectors.getValue("iv_hex").jsonPrimitive.content)
    private val iterations = vectors.getValue("iterations").jsonPrimitive.int
    private val container = Base64.getDecoder().decode(vectors.getValue("container_base64").jsonPrimitive.content)

    @Test
    fun `the phone opens the container the portal wrote`() {
        val opened = SneakernetFormat.open(container, passphrase.toCharArray())
        assertEquals(plaintext, opened.decodeToString())
    }

    @Test
    fun `the phone writes the same bytes the portal wrote`() {
        val sealed =
            SneakernetFormat.seal(
                plaintext = plaintext.toByteArray(),
                passphrase = passphrase.toCharArray(),
                salt = salt,
                iv = iv,
                iterations = iterations,
            )
        assertArrayEquals(container, sealed)
    }

    @Test
    fun `the header names the algorithm the file was written with`() {
        val header = SneakernetFormat.inspect(container)
        assertEquals(SneakernetFormat.VERSION, header.version)
        assertEquals(SneakernetFormat.MODE_PASSPHRASE, header.mode)
        assertEquals(iterations, header.iterations)
        assertArrayEquals(salt, header.salt)
        assertArrayEquals(iv, header.iv)
        assertEquals(vectors.getValue("header_bytes").jsonPrimitive.int, SneakernetFormat.HEADER_BYTES)
    }

    @Test
    fun `a wrong passphrase does not open the file`() {
        val thrown =
            runCatching { SneakernetFormat.open(container, "not the right passphrase".toCharArray()) }
                .exceptionOrNull()
        assertTrue("expected WrongPassphrase, got $thrown", thrown is SneakernetFormat.WrongPassphrase)
    }

    @Test
    fun `a header that declares a count this build would never write is refused`() {
        // Lowering the declared iteration count is the attack the associated data exists for:
        // the file would otherwise open under a much cheaper key. R12-A2-05 adds the arithmetic
        // guard in front of it — one round is not a count this app writes, so the file is refused
        // as foreign rather than derived against.
        val tampered = withIterations(container, 1)
        val thrown = runCatching { SneakernetFormat.open(tampered, passphrase.toCharArray()) }.exceptionOrNull()
        assertTrue("expected NotBundle, got $thrown", thrown is SneakernetFormat.NotBundle)
        assertTrue(
            thrown!!.message!!,
            thrown.message!!.contains("key-stretching rounds"),
        )
    }

    @Test
    fun `an in-band count that is not the one used to seal still fails the tag`() {
        // A count inside the accepted band is honoured, so the AEAD is still what catches a
        // header somebody edited: three hundred thousand rounds derive a different key.
        val tampered = withIterations(container, 300_000)
        val thrown = runCatching { SneakernetFormat.open(tampered, passphrase.toCharArray()) }.exceptionOrNull()
        assertTrue("expected WrongPassphrase, got $thrown", thrown is SneakernetFormat.WrongPassphrase)
    }

    @Test
    fun `the declared iteration count is held to a band before any key is derived`() {
        // `Int.MAX_VALUE` is the denial of service: PBKDF2 would run for hours on the child's
        // phone before the header could ever be authenticated.
        listOf(Int.MAX_VALUE, SneakernetFormat.MAX_ITERATIONS + 1, SneakernetFormat.MIN_ITERATIONS - 1, 1).forEach { count ->
            val thrown = runCatching { SneakernetFormat.requireAcceptableIterations(count) }.exceptionOrNull()
            assertTrue("$count must be refused, got $thrown", thrown is SneakernetFormat.NotBundle)
        }
        listOf(SneakernetFormat.MIN_ITERATIONS, SneakernetFormat.ITERATIONS, SneakernetFormat.MAX_ITERATIONS)
            .forEach { count -> SneakernetFormat.requireAcceptableIterations(count) }
    }

    @Test
    fun `key derivation cannot be talked past the ceiling`() {
        // The guard inside derivation, tested directly: even a caller that skipped the check
        // cannot make one file cost more than the ceiling.
        assertEquals(SneakernetFormat.MAX_ITERATIONS, SneakernetFormat.clampIterations(Int.MAX_VALUE))
        assertEquals(SneakernetFormat.MIN_ITERATIONS, SneakernetFormat.clampIterations(1))
        assertEquals(SneakernetFormat.ITERATIONS, SneakernetFormat.clampIterations(SneakernetFormat.ITERATIONS))
    }

    @Test
    fun `sealing outside the band is refused rather than writing a file it cannot open`() {
        val thrown =
            runCatching {
                SneakernetFormat.seal(
                    plaintext = plaintext.toByteArray(),
                    passphrase = passphrase.toCharArray(),
                    iterations = Int.MAX_VALUE,
                )
            }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $thrown", thrown is IllegalArgumentException)
    }

    @Test
    fun `a tampered body does not open`() {
        val tampered = container.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        val thrown = runCatching { SneakernetFormat.open(tampered, passphrase.toCharArray()) }.exceptionOrNull()
        assertTrue("expected WrongPassphrase, got $thrown", thrown is SneakernetFormat.WrongPassphrase)
    }

    @Test
    fun `a file that is not a bundle is refused by name`() {
        val notABundle = "PDBK-not-a-sneakernet-bundle".toByteArray()
        val thrown = runCatching { SneakernetFormat.open(notABundle, passphrase.toCharArray()) }.exceptionOrNull()
        assertTrue("expected NotBundle, got $thrown", thrown is SneakernetFormat.NotBundle)

        val short = byteArrayOf('P'.code.toByte(), 'D'.code.toByte(), 'S'.code.toByte())
        assertTrue(
            runCatching { SneakernetFormat.inspect(short) }.exceptionOrNull() is SneakernetFormat.NotBundle,
        )
    }

    @Test
    fun `two seals of the same sentence do not produce the same file`() {
        // Random salt and iv per seal: two bundles of the same diary must not be
        // recognisable as the same content to a carrier.
        val first = SneakernetFormat.seal(plaintext.toByteArray(), passphrase.toCharArray())
        val second = SneakernetFormat.seal(plaintext.toByteArray(), passphrase.toCharArray())
        assertNotEquals(
            Base64.getEncoder().encodeToString(first),
            Base64.getEncoder().encodeToString(second),
        )
        assertEquals(plaintext, SneakernetFormat.open(second, passphrase.toCharArray()).decodeToString())
    }

    @Test
    fun `a short passphrase is refused rather than accepted quietly`() {
        val thrown =
            runCatching {
                SneakernetFormat.seal(plaintext.toByteArray(), "short".toCharArray())
            }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $thrown", thrown is IllegalArgumentException)
    }

    private companion object {
        fun loadVectors(): JsonObject {
            val stream = SneakernetFormatTest::class.java.getResourceAsStream("/sneakernet-parity-vectors.json")
            requireNotNull(stream) { "sneakernet-parity-vectors.json is missing from src/test/resources" }
            return stream.use { Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject }
        }

        fun hex(text: String): ByteArray {
            val bytes = text.chunked(2).map { pair -> pair.toInt(16).toByte() }
            return bytes.toByteArray()
        }

        /** The container with bytes 6..9 (the big-endian round count) replaced. */
        fun withIterations(
            container: ByteArray,
            iterations: Int,
        ): ByteArray {
            val edited = container.copyOf()
            edited[6] = (iterations ushr 24).toByte()
            edited[7] = (iterations ushr 16).toByte()
            edited[8] = (iterations ushr 8).toByte()
            edited[9] = iterations.toByte()
            return edited
        }
    }
}
