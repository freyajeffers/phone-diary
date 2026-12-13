package com.jeffers.phonediary.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The entry JAR is the only signature that says "the repository said this" (R9-UP-01).
 *
 * The positive case uses the real repository's `entry.jar` and its real certificate pin — a
 * fixture signed by a key nobody has proves nothing about a verifier that pins a different key.
 * The rest of the file is the adversarial half: a rewritten entry, a stripped signature, a second
 * signer, the wrong pin.
 */
class FdroidEntryJarTest {
    private val productionPin = FdroidIndexVerifier.PINNED_ENTRY_SIGNER_SHA256

    // A throwaway key, generated once and committed with the fixture JAR it signs.
    private val fixturePin = "36233cdbce36f611e14e9d9932f6d027d8198cc7d11876fc9913d7a616fd443c"

    private fun resource(name: String): File {
        val stream = requireNotNull(javaClass.getResourceAsStream("/updates/$name")) { "missing fixture $name" }
        val file = File.createTempFile("pd-entry-", ".jar")
        file.deleteOnExit()
        stream.use { input -> file.outputStream().use(input::copyTo) }
        return file
    }

    private fun indexBytes(): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/updates/fixture-index-v2.json"))
            .use { it.readBytes() }

    @Test
    fun `the production entry jar verifies against the compiled-in repository pin`() {
        val outcome = FdroidEntryJar.verifySignature(resource("prod-entry.jar"), productionPin)

        assertTrue("expected a signed verdict, got $outcome", outcome is FdroidEntryJar.Outcome.Signed)
        val signed = outcome as FdroidEntryJar.Outcome.Signed
        assertEquals(productionPin, signed.signerSha256)
        assertEquals("/index-v2.json", signed.claim.fileName)
        // The live repository's entry names the index it was published with.
        assertEquals(96358L, signed.claim.size)
        assertTrue(signed.claim.timestamp > 1_700_000_000_000L)
    }

    @Test
    fun `a fixture entry jar verifies and its claim accepts the index it names`() {
        val outcome = FdroidEntryJar.verifySignature(resource("fixture-entry.jar"), fixturePin)

        assertTrue("expected a signed verdict, got $outcome", outcome is FdroidEntryJar.Outcome.Signed)
        val accepted = FdroidEntryJar.accept(outcome, indexBytes(), highestAcceptedTimestamp = 0L)
        assertTrue("expected acceptance, got $accepted", accepted is FdroidEntryJar.Outcome.Signed)
    }

    @Test
    fun `an unsigned jar is refused`() {
        val unsigned = rewrap(resource("fixture-entry.jar"), dropSignature = true)

        assertEquals(
            FdroidEntryJar.Outcome.Refused("entry_jar_unsigned"),
            FdroidEntryJar.verifySignature(unsigned, fixturePin),
        )
    }

    @Test
    fun `a jar whose entry was rewritten after signing is refused`() {
        val tampered =
            rewrap(resource("fixture-entry.jar"), replaceEntryJson = """{"timestamp":1,"index":{}}""")

        val outcome = FdroidEntryJar.verifySignature(tampered, fixturePin)
        assertTrue("expected a refusal, got $outcome", outcome is FdroidEntryJar.Outcome.Refused)
    }

    @Test
    fun `a jar carrying two signers is refused`() {
        val outcome = FdroidEntryJar.verifySignature(resource("two-signer.jar"), fixturePin)

        assertEquals(
            FdroidEntryJar.Outcome.Refused("entry_jar_multiple_signers"),
            outcome,
        )
    }

    @Test
    fun `a jar signed by a different key than the pin is refused`() {
        assertEquals(
            FdroidEntryJar.Outcome.Refused("entry_jar_signer_not_pinned"),
            FdroidEntryJar.verifySignature(resource("fixture-entry.jar"), productionPin),
        )
    }

    @Test
    fun `an index whose bytes differ from the signed claim is refused`() {
        val outcome = FdroidEntryJar.verifySignature(resource("fixture-entry.jar"), fixturePin)
        val mutated = indexBytes() + " ".toByteArray()

        val accepted = FdroidEntryJar.accept(outcome, mutated, highestAcceptedTimestamp = 0L)

        assertTrue(accepted is FdroidEntryJar.Outcome.Refused)
        assertTrue((accepted as FdroidEntryJar.Outcome.Refused).reason.startsWith("index_"))
    }

    @Test
    fun `an index older than the last accepted one is refused as a replay`() {
        val outcome = FdroidEntryJar.verifySignature(resource("fixture-entry.jar"), fixturePin)
        val claim = (outcome as FdroidEntryJar.Outcome.Signed).claim

        val accepted =
            FdroidEntryJar.accept(outcome, indexBytes(), highestAcceptedTimestamp = claim.timestamp)

        assertEquals(
            FdroidEntryJar.Outcome.Refused(
                "index_is_older_than_the_last_accepted",
                claim.timestamp.toString(),
            ),
            accepted,
        )
    }

    @Test
    fun `a claim naming a different index file is refused`() {
        val outcome = FdroidEntryJar.verifySignature(resource("fixture-entry.jar"), fixturePin)
        val signed = outcome as FdroidEntryJar.Outcome.Signed
        val redirected =
            FdroidEntryJar.Outcome.Signed(signed.claim.copy(fileName = "/index-v1.json"), signed.signerSha256)

        val accepted = FdroidEntryJar.accept(redirected, indexBytes(), highestAcceptedTimestamp = 0L)

        assertEquals(
            FdroidEntryJar.Outcome.Refused("entry_jar_names_another_index", "/index-v1.json"),
            accepted,
        )
    }

    @Test
    fun `an oversized or missing entry jar is refused before any parsing`() {
        val missing = File("/nonexistent/entry.jar")

        assertEquals(
            FdroidEntryJar.Outcome.Refused("entry_jar_missing_or_oversized"),
            FdroidEntryJar.verifySignature(missing, fixturePin),
        )
        assertEquals(
            FdroidEntryJar.Outcome.Refused("entry_jar_pin_malformed"),
            FdroidEntryJar.verifySignature(resource("fixture-entry.jar"), "not_hex"),
        )
    }

    @Test
    fun `an entry larger than the ceiling is read as oversized, not truncated`() {
        val atCeiling = FdroidEntryJar.boundedRead(ByteArrayInputStream(ByteArray(512)), 512)
        val realCeiling =
            FdroidEntryJar.boundedRead(
                ByteArrayInputStream(ByteArray(FdroidEntryJar.MAX_ENTRY_JSON_BYTES)),
                FdroidEntryJar.MAX_ENTRY_JSON_BYTES,
            )

        assertEquals("exactly the ceiling is still readable", 512, atCeiling?.size)
        assertEquals(
            "the real ceiling is readable at its own size",
            FdroidEntryJar.MAX_ENTRY_JSON_BYTES,
            realCeiling?.size,
        )
        assertNull(
            "one byte over the ceiling is a refusal, never a short read that looks valid",
            FdroidEntryJar.boundedRead(ByteArrayInputStream(ByteArray(513)), 512),
        )
        assertNull(
            "a large stream is refused without reading all of it",
            FdroidEntryJar.boundedRead(ByteArrayInputStream(ByteArray(4096)), 512),
        )
    }

    /** Rewrites the ZIP: drops `META-INF` or replaces `entry.json`, keeping everything else. */
    private fun rewrap(
        source: File,
        dropSignature: Boolean = false,
        replaceEntryJson: String? = null,
    ): File {
        val target = File.createTempFile("pd-entry-rewrapped-", ".jar")
        target.deleteOnExit()
        ZipInputStream(source.inputStream()).use { input ->
            ZipOutputStream(target.outputStream()).use { output ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    if (dropSignature && entry.name.startsWith("META-INF/")) continue
                    output.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == FdroidEntryJar.ENTRY_JSON_NAME && replaceEntryJson != null) {
                        output.write(replaceEntryJson.toByteArray())
                    } else {
                        input.copyTo(output)
                    }
                    output.closeEntry()
                }
            }
        }
        return target
    }
}
