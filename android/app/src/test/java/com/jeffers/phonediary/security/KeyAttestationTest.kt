package com.jeffers.phonediary.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * The parts of [KeyAttestation] that can be proved without a keymaster.
 *
 * Generating a real attested chain needs hardware — the unit-test JVM has no
 * `AndroidKeyStore`, and a stubbed one would prove nothing. What is testable is the
 * wrapping: the PEM shape the server has to parse, and the refusal of a challenge too
 * short to be one. The live half is exercised on a device by
 * `KeyAttestationOnDeviceTest`.
 */
class KeyAttestationTest {
    @Test
    fun `a certificate is wrapped as a 64 column PEM block`() {
        val der = ByteArray(200) { it.toByte() }

        val pem = KeyAttestation.pemOf(der)

        val lines = pem.trimEnd().lines()
        assertEquals("-----BEGIN CERTIFICATE-----", lines.first())
        assertEquals("-----END CERTIFICATE-----", lines.last())
        assertTrue("body lines are 64 characters", lines.drop(1).dropLast(1).all { it.length <= 64 })
        assertEquals("one trailing newline", 1, pem.length - pem.trimEnd().length)

        val body = lines.drop(1).dropLast(1).joinToString("")
        assertTrue(
            "the body decodes back to the original bytes",
            Base64.getDecoder().decode(body).contentEquals(der),
        )
    }

    @Test
    fun `a chain keeps its order, leaf first`() {
        val leaf = ByteArray(16) { 1 }
        val intermediate = ByteArray(16) { 2 }

        val chain = KeyAttestation.chainToPem(listOf(leaf, intermediate))

        assertEquals(2, chain.size)
        assertTrue(chain[0].contains(Base64.getEncoder().encodeToString(leaf)))
        assertTrue(chain[1].contains(Base64.getEncoder().encodeToString(intermediate)))
    }

    @Test
    fun `a public key is wrapped as a SubjectPublicKeyInfo PEM`() {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val publicKey = generator.generateKeyPair().public

        val pem = KeyAttestation.publicKeyPem(publicKey)

        assertTrue(pem.startsWith("-----BEGIN PUBLIC KEY-----"))
        assertTrue(pem.trimEnd().endsWith("-----END PUBLIC KEY-----"))
        val body = pem.lines().filterNot { it.startsWith("-----") }.joinToString("")
        assertTrue(Base64.getDecoder().decode(body).contentEquals(publicKey.encoded))
    }

    @Test
    fun `a challenge that is not a challenge is refused before the Keystore is touched`() {
        val outcome = KeyAttestation.attest(ByteArray(4))

        assertTrue(outcome is KeyAttestation.Outcome.Unavailable)
        assertEquals("challenge too short", (outcome as KeyAttestation.Outcome.Unavailable).reason)
    }
}
