package com.jeffers.phonediary.sneakernet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The band a bundle's declared key-stretching count is held to.
 *
 * The count is read from a file, and the header that carries it is authenticated only
 * *after* the key is derived with it, so the count is the one input to key derivation an
 * attacker controls: `Int.MAX_VALUE` is a CPU denial of service on the child's phone and
 * `1` is a key stretched almost not at all. These pin the boundary behaviour at both ends
 * exactly (one below, the edge, one above) rather than sampling inside the band, and pin
 * that the arithmetic guard inside derivation cannot be talked past even by a caller that
 * skipped the named refusal.
 */
class SneakernetIterationBandTest {
    private val band = SneakernetFormat.MIN_ITERATIONS..SneakernetFormat.MAX_ITERATIONS

    @Test
    fun `the band is a real band, and the written default sits inside it`() {
        assertTrue(SneakernetFormat.MIN_ITERATIONS < SneakernetFormat.MAX_ITERATIONS)
        assertTrue("${SneakernetFormat.ITERATIONS}", SneakernetFormat.ITERATIONS in band)
        // The floor has to be a cost: a hundred thousand PBKDF2 rounds is the least this
        // build will derive, and the ceiling is what a file may ask this phone to spend.
        assertEquals(100_000, SneakernetFormat.MIN_ITERATIONS)
        assertEquals(600_000, SneakernetFormat.MAX_ITERATIONS)
    }

    @Test
    fun `both edges are accepted and neither neighbour is`() {
        SneakernetFormat.requireAcceptableIterations(SneakernetFormat.MIN_ITERATIONS)
        SneakernetFormat.requireAcceptableIterations(SneakernetFormat.MAX_ITERATIONS)

        listOf(
            SneakernetFormat.MIN_ITERATIONS - 1,
            SneakernetFormat.MAX_ITERATIONS + 1,
        ).forEach { count ->
            val thrown =
                runCatching { SneakernetFormat.requireAcceptableIterations(count) }.exceptionOrNull()
            assertTrue("$count must be refused, got $thrown", thrown is SneakernetFormat.NotBundle)
            val message = thrown?.message.orEmpty()
            assertTrue("the sentence must name the count: $message", message.contains("$count"))
            assertTrue("the sentence must say what this app accepts: $message", message.contains("does not accept"))
        }
    }

    @Test
    fun `the degenerate counts are refused, not coerced`() {
        // Zero and negative counts are the "no key derivation at all" case, and Int.MIN_VALUE
        // is the value a coercion bug (negation, unsigned reinterpretation) would turn into a
        // huge positive one.
        listOf(0, -1, Int.MIN_VALUE, Int.MAX_VALUE).forEach { count ->
            val thrown =
                runCatching { SneakernetFormat.requireAcceptableIterations(count) }.exceptionOrNull()
            assertTrue("$count must be refused, got $thrown", thrown is SneakernetFormat.NotBundle)
        }
    }

    @Test
    fun `the arithmetic guard clamps at both ends and leaves the band alone`() {
        assertEquals(SneakernetFormat.MIN_ITERATIONS, SneakernetFormat.clampIterations(0))
        assertEquals(SneakernetFormat.MIN_ITERATIONS, SneakernetFormat.clampIterations(-1))
        assertEquals(SneakernetFormat.MIN_ITERATIONS, SneakernetFormat.clampIterations(Int.MIN_VALUE))
        assertEquals(SneakernetFormat.MIN_ITERATIONS, SneakernetFormat.clampIterations(SneakernetFormat.MIN_ITERATIONS - 1))
        assertEquals(SneakernetFormat.MAX_ITERATIONS, SneakernetFormat.clampIterations(SneakernetFormat.MAX_ITERATIONS + 1))
        assertEquals(SneakernetFormat.MAX_ITERATIONS, SneakernetFormat.clampIterations(Int.MAX_VALUE))

        // Every value inside the band is its own clamp: the guard is a bound, not a policy.
        listOf(SneakernetFormat.MIN_ITERATIONS, SneakernetFormat.ITERATIONS, SneakernetFormat.MAX_ITERATIONS)
            .forEach { count -> assertEquals(count, SneakernetFormat.clampIterations(count)) }
    }

    @Test
    fun `a header declaring an out-of-band count is refused before any key is derived`() {
        // The header is built by hand here so the count is exactly what is declared: a file
        // asking for one round, or for the largest a four-byte field holds, is not a file this
        // build wrote, and `open` refuses it by name through `inspect` + the band check.
        val salt = ByteArray(SneakernetFormat.SALT_BYTES) { it.toByte() }
        val iv = ByteArray(SneakernetFormat.IV_BYTES) { (it + 1).toByte() }
        val passphrase = "correct horse battery staple".toCharArray()

        listOf(0, 1, SneakernetFormat.MIN_ITERATIONS - 1, SneakernetFormat.MAX_ITERATIONS + 1, Int.MAX_VALUE)
            .forEach { count ->
                val container = SneakernetFormat.headerBytes(count, salt, iv) + ByteArray(SneakernetFormat.HEADER_BYTES)
                val thrown = runCatching { SneakernetFormat.open(container, passphrase) }.exceptionOrNull()
                assertTrue("$count must be refused, got $thrown", thrown is SneakernetFormat.NotBundle)
            }
    }

    @Test
    fun `sealing outside the band is refused rather than writing a file it cannot open`() {
        // The writer's rule is the strict one: a count it would refuse on read is refused on
        // write too, so a bundle is never produced that this same build cannot open.
        listOf(0, 1, SneakernetFormat.MIN_ITERATIONS - 1, SneakernetFormat.MAX_ITERATIONS + 1, Int.MAX_VALUE)
            .forEach { count ->
                val thrown =
                    runCatching {
                        SneakernetFormat.seal(
                            plaintext = "hello".toByteArray(),
                            passphrase = "correct horse battery staple".toCharArray(),
                            iterations = count,
                        )
                    }.exceptionOrNull()
                assertTrue("$count must be refused, got $thrown", thrown is IllegalArgumentException)
            }
    }

    @Test
    fun `a bundle sealed at either edge opens again`() {
        // The band is what the writer accepts and the reader accepts: if the two edges of the
        // write rule were outside the read rule, a file written at the edge would not open.
        listOf(SneakernetFormat.MIN_ITERATIONS, SneakernetFormat.MAX_ITERATIONS).forEach { count ->
            val sealed =
                SneakernetFormat.seal(
                    plaintext = "hello".toByteArray(),
                    passphrase = "correct horse battery staple".toCharArray(),
                    iterations = count,
                )
            assertEquals(count, SneakernetFormat.inspect(sealed).iterations)
            assertEquals(
                "hello",
                SneakernetFormat.open(sealed, "correct horse battery staple".toCharArray()).decodeToString(),
            )
        }
    }
}
