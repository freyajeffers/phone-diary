package com.jeffers.phonediary.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * W12-02C: the two schemes a parent's co-signature can use, and every way the packet names
 * that one can look valid while being about the wrong thing.
 */
class ParentCosignVerifierTest {
    @Test
    fun `an ed25519 co-signature over the canonical bytes verifies`() {
        val parent = Ed25519.keyPairGenerator().generateKeyPair()
        val key = pinned("parent-ed", PinnedParentKey.SCHEME_ED25519, pem(parent.public))
        val canonical = """{"rules":{"apps":[]},"v":1}"""

        assertNull(ParentCosignVerifier.verify(ed25519Cosignature(parent, canonical), key, canonical))
    }

    @Test
    fun `an ed25519 co-signature made for other bytes is refused`() {
        val parent = Ed25519.keyPairGenerator().generateKeyPair()
        val key = pinned("parent-ed", PinnedParentKey.SCHEME_ED25519, pem(parent.public))
        val signed = ed25519Cosignature(parent, """{"v":1}""").copy(challengeB64Url = null)

        assertEquals(
            ParentCosignVerifier.SIGNATURE_INVALID,
            ParentCosignVerifier.verify(signed, key, """{"v":2}"""),
        )
    }

    @Test
    fun `a co-signature is matched to its pinned key and scheme`() {
        val parent = Ed25519.keyPairGenerator().generateKeyPair()
        val key = pinned("parent-ed", PinnedParentKey.SCHEME_ED25519, pem(parent.public))
        val signed = ed25519Cosignature(parent, "canonical")

        assertEquals(
            ParentCosignVerifier.KEY_MISMATCH,
            ParentCosignVerifier.verify(signed.copy(parentKeyId = "someone-else"), key, "canonical"),
        )
        assertEquals(
            ParentCosignVerifier.SCHEME_MISMATCH,
            ParentCosignVerifier.verify(signed.copy(scheme = PinnedParentKey.SCHEME_WEBAUTHN_ES256), key, "canonical"),
        )
        assertEquals(ParentCosignVerifier.MISSING, ParentCosignVerifier.verify(null, key, "canonical"))
        assertEquals(ParentCosignVerifier.KEY_UNKNOWN, ParentCosignVerifier.verify(signed, null, "canonical"))
    }

    @Test
    fun `a stored challenge that names another canonical is refused even when the signature is real`() {
        val parent = Ed25519.keyPairGenerator().generateKeyPair()
        val key = pinned("parent-ed", PinnedParentKey.SCHEME_ED25519, pem(parent.public))
        val signed = ed25519Cosignature(parent, "canonical").copy(challengeB64Url = b64Url("other".toByteArray()))

        assertEquals(ParentCosignVerifier.CHALLENGE, ParentCosignVerifier.verify(signed, key, "canonical"))
    }

    @Test
    fun `a valid webauthn assertion verifies with presence and user verification`() {
        val parent = ecKeyPair()
        val rpId = "portal.freyajeffers.rocks"
        val key = PinnedParentKey("parent-key", PinnedParentKey.SCHEME_WEBAUTHN_ES256, pem(parent.public), rpId)
        val canonical = """{"kind":"unenroll_device_owner","v":2}"""

        val assertion = webAuthnCosignature(parent, rpId, canonical, flags = 0x05)
        assertNull(ParentCosignVerifier.verify(assertion, key, canonical))
    }

    @Test
    fun `a webauthn assertion without user verification is refused`() {
        val parent = ecKeyPair()
        val rpId = "portal.freyajeffers.rocks"
        val key = PinnedParentKey("parent-key", PinnedParentKey.SCHEME_WEBAUTHN_ES256, pem(parent.public), rpId)
        val canonical = "canonical"

        val presenceOnly = webAuthnCosignature(parent, rpId, canonical, flags = 0x01)
        assertEquals(
            ParentCosignVerifier.USER_VERIFICATION,
            ParentCosignVerifier.verify(presenceOnly, key, canonical),
        )
    }

    @Test
    fun `a webauthn assertion without user presence is refused`() {
        val parent = ecKeyPair()
        val rpId = "portal.freyajeffers.rocks"
        val key = PinnedParentKey("parent-key", PinnedParentKey.SCHEME_WEBAUTHN_ES256, pem(parent.public), rpId)
        val canonical = "canonical"

        val verificationOnly = webAuthnCosignature(parent, rpId, canonical, flags = 0x04)
        assertEquals(
            ParentCosignVerifier.USER_PRESENCE,
            ParentCosignVerifier.verify(verificationOnly, key, canonical),
        )
    }

    @Test
    fun `a webauthn assertion from another relying party is refused`() {
        val parent = ecKeyPair()
        val key =
            PinnedParentKey(
                "parent-key",
                PinnedParentKey.SCHEME_WEBAUTHN_ES256,
                pem(parent.public),
                "portal.freyajeffers.rocks",
            )
        val canonical = "canonical"
        val otherRp = webAuthnCosignature(parent, "evil.example", canonical, flags = 0x05)

        assertEquals(ParentCosignVerifier.RP_ID, ParentCosignVerifier.verify(otherRp, key, canonical))
    }

    @Test
    fun `a webauthn assertion of the registration type is refused`() {
        val parent = ecKeyPair()
        val rpId = "portal.freyajeffers.rocks"
        val key = PinnedParentKey("parent-key", PinnedParentKey.SCHEME_WEBAUTHN_ES256, pem(parent.public), rpId)
        val canonical = "canonical"
        val created = webAuthnCosignature(parent, rpId, canonical, flags = 0x05, type = "webauthn.create")

        assertEquals(ParentCosignVerifier.TYPE_INVALID, ParentCosignVerifier.verify(created, key, canonical))
    }

    @Test
    fun `a webauthn assertion for another challenge is refused`() {
        val parent = ecKeyPair()
        val rpId = "portal.freyajeffers.rocks"
        val key = PinnedParentKey("parent-key", PinnedParentKey.SCHEME_WEBAUTHN_ES256, pem(parent.public), rpId)
        val canonical = "canonical"
        val wrong = webAuthnCosignature(parent, rpId, canonical, flags = 0x05, challengeOverride = b64Url("other".toByteArray()))

        assertEquals(ParentCosignVerifier.CHALLENGE, ParentCosignVerifier.verify(wrong, key, canonical))
    }

    private fun pinned(
        id: String,
        scheme: String,
        pem: String,
    ): PinnedParentKey = PinnedParentKey(id, scheme, pem)

    private fun ed25519Cosignature(
        parent: KeyPair,
        canonical: String,
    ): ParentCosignature {
        val signature =
            Ed25519.signature().run {
                initSign(parent.private)
                update(canonical.toByteArray(Charsets.UTF_8))
                sign()
            }
        return ParentCosignature(
            parentKeyId = "parent-ed",
            scheme = PinnedParentKey.SCHEME_ED25519,
            signatureB64 = b64Url(signature),
            challengeB64Url = b64Url(sha256(canonical.toByteArray(Charsets.UTF_8))),
        )
    }

    @Suppress("LongParameterList")
    private fun webAuthnCosignature(
        parent: KeyPair,
        rpId: String,
        canonical: String,
        flags: Int,
        type: String = "webauthn.get",
        challengeOverride: String? = null,
    ): ParentCosignature {
        val challenge = challengeOverride ?: b64Url(sha256(canonical.toByteArray(Charsets.UTF_8)))
        val clientData =
            """{"type":"$type","challenge":"$challenge","origin":"https://portal.freyajeffers.rocks","crossOrigin":false}"""
        val authData = sha256(rpId.toByteArray(Charsets.UTF_8)) + byteArrayOf(flags.toByte()) + ByteArray(4)
        val message = authData + sha256(clientData.toByteArray(Charsets.UTF_8))
        val der =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(parent.private)
                update(message)
                sign()
            }
        return ParentCosignature(
            parentKeyId = "parent-key",
            scheme = PinnedParentKey.SCHEME_WEBAUTHN_ES256,
            signatureB64 = b64Url(der),
            authenticatorDataB64Url = b64Url(authData),
            clientDataJsonB64Url = b64Url(clientData.toByteArray(Charsets.UTF_8)),
            challengeB64Url = challenge,
        )
    }

    private fun ecKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun pem(publicKey: java.security.PublicKey): String =
        "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(publicKey.encoded) +
            "\n-----END PUBLIC KEY-----"

    private fun b64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
