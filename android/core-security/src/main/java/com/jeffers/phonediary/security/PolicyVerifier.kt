package com.jeffers.phonediary.security

import java.security.PublicKey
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
 * arrived in Android 13, which is this build's floor (`minSdk` 33): the platform
 * provider is therefore always present, but *which* provider an OEM image ships
 * is the OEM's choice, and this check decides whether a signed policy is applied
 * at all. A pinned implementation is the same answer on every phone.
 */
object PolicyVerifier {
    /** Parses a PEM `SubjectPublicKeyInfo` block into a public key. */
    fun publicKeyFromPem(pem: String): PublicKey {
        val base64 =
            pem
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .filterNot { it.isWhitespace() }

        val der = Base64.getDecoder().decode(base64)
        return Ed25519.keyFactory().generatePublic(X509EncodedKeySpec(der))
    }

    /**
     * @param publicKeyPem the pinned key from the app, or a rotated key fetched
     *   through `rpc_signing_key_v1` and stored after the same pinning rules.
     * @param canonical the exact bytes the server hashed — `body_sha256` must be
     *   recomputed over these and compared, never trusted from the envelope.
     * @param signature raw 64-byte Ed25519 signature.
     */
    fun verify(
        publicKeyPem: String,
        canonical: ByteArray,
        signature: ByteArray,
    ): Boolean {
        if (signature.size != 64) return false
        return runCatching {
            val verifier = Ed25519.signature()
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

        data class Invalid(
            val reason: String,
        ) : Result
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
        val signature =
            runCatching { Base64.getDecoder().decode(signatureBase64) }
                .getOrElse { return Result.Invalid("signature_not_base64") }
        if (!PolicyVerifier.verify(publicKeyPem, canonical, signature)) {
            return Result.Invalid("signature_invalid")
        }
        return Result.Valid
    }

    /**
     * The v2 shape: a signature over the exact tagged bytes, with no hash comparison.
     *
     * v1 can compare `sha256(signed bytes)` to a value the server reported because the signed
     * bytes *are* the policy body. A v2 signature covers a tag and an envelope, and the hash
     * the fetch reports is the body's — so the two are no longer the same value, and folding
     * that comparison in here would make every v2 delivery fail the v1 rule. The caller checks
     * the body hash separately ([PolicyAcceptance] does), which is why this stays a bare
     * signature check with a reason.
     */
    fun verifySignature(
        publicKeyPem: String,
        signedBytes: ByteArray,
        signature: ByteArray,
    ): Boolean = PolicyVerifier.verify(publicKeyPem, signedBytes, signature)

    /** @return a stable refusal reason, or null when the signature verifies. */
    fun checkSignature(
        publicKeyPem: String,
        signedBytes: ByteArray,
        signatureBase64: String,
    ): String? {
        val signature =
            runCatching { Base64.getDecoder().decode(signatureBase64) }
                .getOrElse { return "signature_not_base64" }
        return if (verifySignature(publicKeyPem, signedBytes, signature)) null else "signature_invalid"
    }
}
