package com.jeffers.phonediary.security

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Security
import java.util.Base64

/**
 * The device's own Ed25519 identity.
 *
 * Two things depend on this key: it is bound to the device row at enrollment
 * (so the server knows which phone is talking), and later it signs the event
 * batches so the server can tell a replay from a fresh upload. The private half
 * never leaves the device, and the public half is what the parent sees as a
 * fingerprint.
 */
object DeviceKeys {

    private const val PROVIDER = "BC"

    init {
        if (Security.getProvider(PROVIDER) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    /** Generates a fresh Ed25519 keypair. Called once, at enrollment. */
    fun generate(): KeyPair =
        KeyPairGenerator.getInstance("Ed25519", PROVIDER).generateKeyPair()

    /** The PEM `SubjectPublicKeyInfo` the server stores for this device. */
    fun publicKeyPem(keyPair: KeyPair): String {
        val base64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        return buildString {
            appendLine("-----BEGIN PUBLIC KEY-----")
            base64.chunked(64).forEach { appendLine(it) }
            appendLine("-----END PUBLIC KEY-----")
        }
    }

    /** Raw signature over an arbitrary message, for batch signing later. */
    fun sign(keyPair: KeyPair, message: ByteArray): ByteArray =
        java.security.Signature.getInstance("Ed25519", PROVIDER).run {
            initSign(keyPair.private)
            update(message)
            sign()
        }

    /**
     * Short, human-readable identity for the parent: the SHA-256 of the SPKI,
     * as colon-separated hex. This is what the enrollment response shows so a
     * parent can confirm they paired the phone in front of them.
     */
    fun fingerprint(keyPair: KeyPair): String =
        MessageDigest.getInstance("SHA-256")
            .digest(keyPair.public.encoded)
            .joinToString(":") { "%02x".format(it) }
}
