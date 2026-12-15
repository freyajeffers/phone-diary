package com.jeffers.phonediary.security

/**
 * A parent's co-signing key, as pinned on this phone (W12-02C).
 *
 * The key material is public and is pinned at the moment custody latches. After the latch the
 * only key that may verify a parent's signature is the one stored here — never a PEM that
 * travelled beside a policy or a command, because the server that would supply it is the
 * adversary the latch exists for.
 */
data class PinnedParentKey(
    val parentKeyId: String,
    val scheme: String,
    val publicKeyPem: String,
    val rpId: String = "",
) {
    companion object {
        /** The printable recovery key: raw Ed25519 over the canonical bytes. */
        const val SCHEME_ED25519: String = "ed25519"

        /** A hardware WebAuthn credential: ECDSA-P256 over `authenticatorData || sha256(clientData)`. */
        const val SCHEME_WEBAUTHN_ES256: String = "webauthn_es256"

        val SCHEMES: Set<String> = setOf(SCHEME_ED25519, SCHEME_WEBAUTHN_ES256)
    }
}

/**
 * The other parent's half of a 2-of-2 authorisation, as `sign-policy` stored it.
 *
 * `challenge_b64url` is optional on the wire because a client posts only the signature; when
 * it is present it must equal the digest of the canonical bytes being verified, which is the
 * binding Postgres checks and this class re-checks independently.
 */
data class ParentCosignature(
    val parentKeyId: String,
    val scheme: String,
    val signatureB64: String,
    val authenticatorDataB64Url: String? = null,
    val clientDataJsonB64Url: String? = null,
    val challengeB64Url: String? = null,
)
