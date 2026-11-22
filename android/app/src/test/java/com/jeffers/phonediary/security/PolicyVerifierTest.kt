package com.jeffers.phonediary.security

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Security
import java.security.Signature
import java.util.Base64

/**
 * The device is the enforcement point for policy authenticity, so this is the
 * most consequential test in the client: if verification silently passes when
 * it should fail, the signature buys nothing.
 */
class PolicyVerifierTest {

    init {
        if (Security.getProvider("BC") == null) Security.addProvider(BouncyCastleProvider())
    }

    private fun newKeyPair() =
        KeyPairGenerator.getInstance("Ed25519", "BC").apply { initialize(256) }.generateKeyPair()

    private fun pem(publicKey: java.security.PublicKey): String {
        val body = Base64.getEncoder().encodeToString(publicKey.encoded)
        return "-----BEGIN PUBLIC KEY-----\n$body\n-----END PUBLIC KEY-----\n"
    }

    private fun sign(privateKey: java.security.PrivateKey, message: ByteArray): ByteArray =
        Signature.getInstance("Ed25519", "BC").run {
            initSign(privateKey)
            update(message)
            sign()
        }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private val canonical = """{"rules": {"apps": [], "exceptions": [{"kind": "emergency_calling"}]}}"""
        .toByteArray()

    @Test
    fun `a genuine signature verifies`() {
        val kp = newKeyPair()
        val sig = sign(kp.private, canonical)
        assertTrue(PolicyVerifier.verify(pem(kp.public), canonical, sig))
    }

    @Test
    fun `a single changed byte in the policy invalidates the signature`() {
        val kp = newKeyPair()
        val sig = sign(kp.private, canonical)
        val tampered = canonical.copyOf().also { it[10] = (it[10] + 1).toByte() }
        assertFalse(PolicyVerifier.verify(pem(kp.public), tampered, sig))
    }

    @Test
    fun `a signature from a different key is refused`() {
        val signer = newKeyPair()
        val other = newKeyPair()
        val sig = sign(signer.private, canonical)
        assertFalse(PolicyVerifier.verify(pem(other.public), canonical, sig))
    }

    @Test
    fun `a wrong length signature is refused without throwing`() {
        val kp = newKeyPair()
        assertFalse(PolicyVerifier.verify(pem(kp.public), canonical, ByteArray(32)))
    }

    @Test
    fun `malformed key material is refused without throwing`() {
        assertFalse(PolicyVerifier.verify("-----BEGIN PUBLIC KEY-----\nnotakey\n-----END PUBLIC KEY-----", canonical, ByteArray(64)))
        assertFalse(PolicyVerifier.verify("", canonical, ByteArray(64)))
    }

    @Test
    fun `the envelope check accepts a hash and signature that agree`() {
        val kp = newKeyPair()
        val sig = sign(kp.private, canonical)
        val result = PolicyEnvelopeCheck.verify(
            publicKeyPem = pem(kp.public),
            canonical = canonical,
            signatureBase64 = Base64.getEncoder().encodeToString(sig),
            expectedSha256Hex = sha256Hex(canonical),
            sha256 = ::sha256Hex,
        )
        assertEquals(PolicyEnvelopeCheck.Result.Valid, result)
    }

    @Test
    fun `the envelope check refuses a hash that does not match the bytes`() {
        val kp = newKeyPair()
        val sig = sign(kp.private, canonical)
        val result = PolicyEnvelopeCheck.verify(
            publicKeyPem = pem(kp.public),
            canonical = canonical,
            signatureBase64 = Base64.getEncoder().encodeToString(sig),
            expectedSha256Hex = sha256Hex("something else".toByteArray()),
            sha256 = ::sha256Hex,
        )
        assertEquals(PolicyEnvelopeCheck.Result.Invalid("hash_mismatch"), result)
    }

    @Test
    fun `the envelope check refuses a signature that is not base64`() {
        val kp = newKeyPair()
        val result = PolicyEnvelopeCheck.verify(
            publicKeyPem = pem(kp.public),
            canonical = canonical,
            signatureBase64 = "!!!not base64!!!",
            expectedSha256Hex = sha256Hex(canonical),
            sha256 = ::sha256Hex,
        )
        assertEquals(PolicyEnvelopeCheck.Result.Invalid("signature_not_base64"), result)
    }
}
