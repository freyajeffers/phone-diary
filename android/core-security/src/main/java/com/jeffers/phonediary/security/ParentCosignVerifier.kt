package com.jeffers.phonediary.security

import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Verifies a parent's co-signature against a key this phone pinned locally (W12-02C).
 *
 * Two schemes, and they are not interchangeable:
 *
 *  - `ed25519` is the printable recovery key: a raw 64-byte signature over the canonical bytes.
 *  - `webauthn_es256` is a hardware credential. The signed message is
 *    `authenticatorData || sha256(clientDataJSON)`, the challenge inside `clientDataJSON` is
 *    `base64url(sha256(canonical))`, the relying-party hash must be this key's `rpId`, and both
 *    the user-present and user-verified flags must be set. Presence alone would only prove that
 *    whoever holds the key touched it, not that the parent agreed.
 *
 * Every refusal is a stable string so a caller can map it to its own one-sentence answer. The
 * key is always passed in by the caller — this class never accepts one from the signed input.
 */
object ParentCosignVerifier {
    const val MISSING: String = "parent_cosignature_missing"
    const val KEY_UNKNOWN: String = "parent_key_unknown"
    const val KEY_MISMATCH: String = "parent_key_mismatch"
    const val SCHEME_MISMATCH: String = "parent_scheme_mismatch"
    const val SCHEME_UNSUPPORTED: String = "parent_scheme_unsupported"
    const val MALFORMED: String = "parent_cosignature_malformed"
    const val CHALLENGE: String = "parent_challenge_mismatch"
    const val TYPE_INVALID: String = "parent_type_invalid"
    const val RP_ID: String = "parent_rp_id_mismatch"
    const val USER_PRESENCE: String = "parent_user_presence_missing"
    const val USER_VERIFICATION: String = "parent_user_verification_missing"
    const val KEY_UNUSABLE: String = "parent_key_unusable"
    const val SIGNATURE_INVALID: String = "parent_signature_invalid"

    /** @return null when the co-signature verifies, otherwise a stable refusal reason. */
    fun verify(
        cosignature: ParentCosignature?,
        key: PinnedParentKey?,
        canonicalText: String,
    ): String? {
        if (cosignature == null) return MISSING
        if (key == null) return KEY_UNKNOWN
        if (cosignature.parentKeyId != key.parentKeyId) return KEY_MISMATCH
        if (cosignature.scheme != key.scheme) return SCHEME_MISMATCH
        val storedChallenge = cosignature.challengeB64Url
        if (storedChallenge != null && storedChallenge != base64UrlNoPad(sha256Bytes(canonicalText))) {
            return CHALLENGE
        }
        return when (key.scheme) {
            PinnedParentKey.SCHEME_ED25519 -> verifyEd25519(cosignature, key, canonicalText)
            PinnedParentKey.SCHEME_WEBAUTHN_ES256 -> verifyWebAuthn(cosignature, key, canonicalText)
            else -> SCHEME_UNSUPPORTED
        }
    }

    private fun verifyEd25519(
        cosignature: ParentCosignature,
        key: PinnedParentKey,
        canonicalText: String,
    ): String? {
        val signature = decodeBase64Flexible(cosignature.signatureB64) ?: return MALFORMED
        if (signature.size != 64) return MALFORMED
        val valid = PolicyVerifier.verify(key.publicKeyPem, canonicalText.toByteArray(Charsets.UTF_8), signature)
        return if (valid) null else SIGNATURE_INVALID
    }

    private fun verifyWebAuthn(
        cosignature: ParentCosignature,
        key: PinnedParentKey,
        canonicalText: String,
    ): String? {
        val parts = decodeWebAuthn(cosignature) ?: return MALFORMED
        val failure = clientDataRefusal(parts.fields, canonicalText) ?: authDataRefusal(parts.authData, key)
        if (failure != null) return failure
        val publicKey = ecPublicKey(key.publicKeyPem) ?: return KEY_UNUSABLE
        val message = parts.authData + sha256Bytes(parts.clientData)
        val der = derSignature(parts.signature) ?: return MALFORMED
        val valid =
            runCatching {
                Signature.getInstance("SHA256withECDSA").run {
                    initVerify(publicKey)
                    update(message)
                    verify(der)
                }
            }.getOrDefault(false)
        return if (valid) null else SIGNATURE_INVALID
    }

    /** The bytes a WebAuthn assertion is made of, or null when any of them is missing. */
    private data class WebAuthnParts(
        val clientData: ByteArray,
        val authData: ByteArray,
        val signature: ByteArray,
        val fields: Map<String, String>,
    )

    private fun decodeWebAuthn(cosignature: ParentCosignature): WebAuthnParts? {
        val clientEncoded = cosignature.clientDataJsonB64Url ?: return null
        val authEncoded = cosignature.authenticatorDataB64Url ?: return null
        val clientData = decodeBase64Flexible(clientEncoded) ?: return null
        val authData = decodeBase64Flexible(authEncoded) ?: return null
        val signature = decodeBase64Flexible(cosignature.signatureB64) ?: return null
        val fields = ClientDataJson.parse(String(clientData, Charsets.UTF_8)) ?: return null
        return WebAuthnParts(clientData, authData, signature, fields)
    }

    private fun clientDataRefusal(
        fields: Map<String, String>,
        canonicalText: String,
    ): String? {
        if (fields["type"] != "webauthn.get") return TYPE_INVALID
        val expected = base64UrlNoPad(sha256Bytes(canonicalText))
        if (fields["challenge"] != expected) return CHALLENGE
        return null
    }

    private fun authDataRefusal(
        authData: ByteArray,
        key: PinnedParentKey,
    ): String? {
        if (authData.size < 37) return MALFORMED
        val rpId = key.rpId.ifBlank { return RP_ID }
        val rpIdHash = sha256Bytes(rpId)
        if (!authData.copyOfRange(0, 32).contentEquals(rpIdHash)) return RP_ID
        val flags = authData[32].toInt() and 0xFF
        if (flags and 0x01 == 0) return USER_PRESENCE
        if (flags and 0x04 == 0) return USER_VERIFICATION
        return null
    }
}

/** Accepts standard and URL-safe base64 with or without padding; whitespace is a paste artefact. */
private fun decodeBase64Flexible(value: String): ByteArray? {
    val packed = value.filterNot { it.isWhitespace() }
    if (packed.isEmpty()) return null
    val normal = packed.replace('-', '+').replace('_', '/')
    if (normal.any { it !in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=" }) return null
    val padded = normal.trimEnd('=') + "=".repeat((4 - normal.trimEnd('=').length % 4) % 4)
    return runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
}

private fun sha256Bytes(text: String): ByteArray = sha256Bytes(text.toByteArray(Charsets.UTF_8))

private fun sha256Bytes(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

private fun base64UrlNoPad(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun ecPublicKey(pem: String): PublicKey? {
    val body =
        pem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .filterNot { it.isWhitespace() }
    val der = runCatching { Base64.getDecoder().decode(body) }.getOrNull() ?: return null
    return runCatching {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
    }.getOrNull()
}

/** WebAuthn sends DER; a raw 64-byte `r || s` pair is converted so both forms verify. */
private fun derSignature(signature: ByteArray): ByteArray? {
    if (signature.size != 64) {
        return if (signature.isNotEmpty() && signature[0] == 0x30.toByte()) signature else null
    }
    val r = derInteger(signature.copyOfRange(0, 32))
    val s = derInteger(signature.copyOfRange(32, 64))
    val body = r + s
    if (body.size >= 0x80) return null
    return byteArrayOf(0x30, body.size.toByte()) + body
}

private fun derInteger(value: ByteArray): ByteArray {
    var start = 0
    while (start < value.size - 1 && value[start] == 0.toByte()) start += 1
    val trimmed = value.copyOfRange(start, value.size)
    val needsPad = trimmed[0].toInt() < 0
    val body = if (needsPad) byteArrayOf(0x00) + trimmed else trimmed
    return byteArrayOf(0x02, body.size.toByte()) + body
}
