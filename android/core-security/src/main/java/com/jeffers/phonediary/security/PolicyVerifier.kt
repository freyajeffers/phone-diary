package com.jeffers.phonediary.security

import java.security.KeyFactory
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
        // The compiled BC provider instance on some OEM images (Samsung in particular) parses
        // the key but has no Ed25519 in the provider, so the KeyFactory throws before any
        // signature check. The platform provider is mandatory at minSdk 33 and reads the same
        // SPKI DER, so fall back to it when BC cannot produce the key — otherwise the failure
        // looks like a bad signature and the platform fallback in verify() never runs (it needs
        // a parsed key first).
        return runCatching { Ed25519.keyFactory().generatePublic(X509EncodedKeySpec(der)) }
            .getOrNull()
            ?: KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(der))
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
        val publicKey = runCatching { publicKeyFromPem(publicKeyPem) }.getOrNull() ?: return false
        return verifyWithProvider(Ed25519.provider, publicKey, canonical, signature) ||
            // Samsung Android builds can expose a BC-compatible Ed25519 implementation that
            // parses the key but rejects a valid wire signature. The platform provider is
            // mandatory at our minSdk (33), and it verifies the same SPKI key and bytes.
            verifyWithProvider(null, publicKey, canonical, signature)
    }

    private fun verifyWithProvider(
        provider: java.security.Provider?,
        publicKey: PublicKey,
        canonical: ByteArray,
        signature: ByteArray,
    ): Boolean =
        runCatching {
            val verifier =
                if (provider == null) {
                    java.security.Signature.getInstance("Ed25519")
                } else {
                    java.security.Signature.getInstance("Ed25519", provider)
                }
            verifier.initVerify(publicKey)
            verifier.update(canonical)
            verifier.verify(signature)
        }.getOrDefault(false)
}

/**
 * The second signature a latched household's policy or offboarding must carry (W12-02C).
 *
 * The server's signature is checked first and always. Once custody has latched, one key is not
 * enough: a policy or a teardown has to carry the other parent's signature as well, made over
 * the same canonical bytes, verified against the key this phone pinned — never against a PEM
 * that arrived with the document. `refusal()` answers null only when both halves are present
 * and valid, and one stable reason otherwise so a caller can keep the sentence it shows.
 */
class ParentCustodyCheck(
    val latched: Boolean,
    val canonicalText: String,
    val cosignature: ParentCosignature?,
    val pinnedKey: (String) -> PinnedParentKey?,
) {
    /** @return null when this policy needs no second signature or has a valid one. */
    fun refusal(): String? {
        if (!latched) return null
        val signature = cosignature ?: return MISSING_OR_INVALID
        val key = pinnedKey(signature.parentKeyId) ?: return MISSING_OR_INVALID
        return if (ParentCosignVerifier.verify(signature, key, canonicalText) == null) {
            null
        } else {
            MISSING_OR_INVALID
        }
    }

    companion object {
        const val MISSING_OR_INVALID: String = "missing_or_invalid_parent_cosignature"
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

    /**
     * @param custody the second signature this delivery needs when the family has latched, or
     *   null for the unlatched path. It is checked only after the server signature verifies,
     *   so a malformed first signature cannot spend a parent-key verification.
     */
    @Suppress("LongParameterList")
    fun verify(
        publicKeyPem: String,
        canonical: ByteArray,
        signatureBase64: String,
        expectedSha256Hex: String,
        sha256: (ByteArray) -> String,
        custody: ParentCustodyCheck? = null,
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
        custody?.refusal()?.let { return Result.Invalid(it) }
        return Result.Valid
    }

    /**
     * The v2 shape with the second signature: the server signs the tagged bytes, a parent signs
     * the body canonical, and both are checked before anything is applied.
     *
     * The body hash is the caller's check ([com.jeffers.phonediary.data.PolicyAcceptance] owns
     * it), because the v2 signature and the v2 body hash are deliberately different values.
     */
    fun verifyTagged(
        publicKeyPem: String,
        signedBytes: ByteArray,
        signatureBase64: String,
        custody: ParentCustodyCheck? = null,
    ): Result {
        val signature =
            runCatching { Base64.getDecoder().decode(signatureBase64) }
                .getOrElse { return Result.Invalid("signature_not_base64") }
        if (!PolicyVerifier.verify(publicKeyPem, signedBytes, signature)) {
            return Result.Invalid("signature_invalid")
        }
        custody?.refusal()?.let { return Result.Invalid(it) }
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
