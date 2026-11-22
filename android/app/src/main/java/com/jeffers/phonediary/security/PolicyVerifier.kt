package com.jeffers.phonediary.security

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Security
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Verifies a published policy envelope against a pinned Ed25519 public key.
 *
 * This is the enforcement point of the whole design (§19.3): the server stores
 * a signature, but only the device can decide the policy is genuine. A device
 * that skips this check is trusting the server to be honest, which defeats the
 * purpose of signing at all.
 *
 * BouncyCastle is used rather than the platform provider because Ed25519 only
 * arrived in Android 13 and minSdk stays 31. A version check would leave older
 * devices silently unverified, which is worse than an extra dependency.
 */
object PolicyVerifier {

    private const val PROVIDER = "BC"

    init {
        if (Security.getProvider(PROVIDER) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    /** Parses a PEM `SubjectPublicKeyInfo` block into a public key. */
    fun publicKeyFromPem(pem: String): PublicKey {
        val base64 = pem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .filterNot { it.isWhitespace() }

        val der = Base64.getDecoder().decode(base64)
        return KeyFactory.getInstance("Ed25519", PROVIDER)
            .generatePublic(X509EncodedKeySpec(der))
    }

    /**
     * @param publicKeyPem the pinned key from the app, or a rotated key fetched
     *   through `rpc_signing_key_v1` and stored after the same pinning rules.
     * @param canonical the exact bytes the server hashed — `body_sha256` must be
     *   recomputed over these and compared, never trusted from the envelope.
     * @param signature raw 64-byte Ed25519 signature.
     */
    fun verify(publicKeyPem: String, canonical: ByteArray, signature: ByteArray): Boolean {
        if (signature.size != 64) return false
        return runCatching {
            val verifier = Signature.getInstance("Ed25519", PROVIDER)
            verifier.initVerify(publicKeyFromPem(publicKeyPem))
            verifier.update(canonical)
            verifier.verify(signature)
        }.getOrDefault(false)
    }
}

/**
 * The full check a device performs before applying a policy: the signature must
 * verify, and the hash the server reported must match the bytes actually signed.
 * Returns a reason on failure so the device can report why it refused.
 */
object PolicyEnvelopeCheck {

    sealed interface Result {
        data object Valid : Result
        data class Invalid(val reason: String) : Result
    }

    fun verify(
        publicKeyPem: String,
        canonical: ByteArray,
        signatureBase64: String,
        expectedSha256Hex: String,
        sha256: (ByteArray) -> String,
    ): Result {
        val actualHash = sha256(canonical)
        if (!actualHash.equals(expectedSha256Hex, ignoreCase = true)) {
            return Result.Invalid("hash_mismatch")
        }
        val signature = runCatching { Base64.getDecoder().decode(signatureBase64) }
            .getOrElse { return Result.Invalid("signature_not_base64") }
        if (!PolicyVerifier.verify(publicKeyPem, canonical, signature)) {
            return Result.Invalid("signature_invalid")
        }
        return Result.Valid
    }
}
