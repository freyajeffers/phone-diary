package com.jeffers.phonediary.data

import com.jeffers.phonediary.db.PolicyRow
import com.jeffers.phonediary.security.PolicyVerifier
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Base64

/**
 * The signature half of the Diary audit: what was signed, and does it still verify.
 *
 * Split from [DiaryAudit] because a signature is a different question from a hash. A hash
 * answers "are these bytes what they were", which the row itself can settle; a signature
 * answers "did the key this phone trusts make them", which needs the pin (for a policy) or
 * this phone's own key (for a receipt) -- and never a key carried in the row being checked.
 * Every answer here is computed, never read from a stored flag: a `verified: true` column
 * would be exactly as trustworthy as the row it sits in.
 */
object DiarySignatures {
    /** One signature's answer, the key it is about, and the sentence that explains a refusal. */
    data class SignatureCheck(
        val answer: DiaryAudit.Signature,
        val keyId: String,
        val reason: String?,
    )

    private const val SIGNATURE_BYTES = 64

    /**
     * The policy row's signature, checked against the compiled pin.
     *
     * The cases are kept apart on purpose: a row written before the signature was stored is
     * [DiaryAudit.Signature.NOT_SIGNED] (nothing to blame), a row whose key this build does
     * not carry is [DiaryAudit.Signature.KEY_UNKNOWN] (not the row's fault either), and only
     * a signature that was actually checked and failed is
     * [DiaryAudit.Signature.NOT_VERIFIED]. The PEM used is the pin's, never the row's own
     * `signing_key_pem`: checking a signature against a key that travelled with it proves
     * only that the document is self-consistent.
     */
    fun policy(
        row: PolicyRow,
        pinnedKeys: Map<String, String>,
    ): SignatureCheck {
        val signature = row.signature
        val pem = pinnedKeys[row.keyId]
        if (signature == null) {
            return SignatureCheck(
                DiaryAudit.Signature.NOT_SIGNED,
                row.keyId,
                "this policy was stored before its signature was kept",
            )
        }
        if (pem == null) {
            return SignatureCheck(
                DiaryAudit.Signature.KEY_UNKNOWN,
                row.keyId,
                "the key that signed this policy is not one this app was built with",
            )
        }
        val signed =
            when (row.envelopeVersion) {
                PolicyAcceptance.ENVELOPE_V2 ->
                    row.signedPayload?.let { payload ->
                        runCatching { Base64.getDecoder().decode(payload) }.getOrNull()
                    }
                PolicyAcceptance.ENVELOPE_V1 -> row.canonical.toByteArray(Charsets.UTF_8)
                else -> null
            } ?: return SignatureCheck(DiaryAudit.Signature.NOT_SIGNED, row.keyId, "the signed bytes were not kept")
        val cipher = runCatching { Base64.getDecoder().decode(signature) }.getOrNull()
        if (cipher == null || cipher.size != SIGNATURE_BYTES) {
            return SignatureCheck(
                DiaryAudit.Signature.NOT_VERIFIED,
                row.keyId,
                "the signature is not a 64-byte Ed25519 signature",
            )
        }
        val valid = runCatching { PolicyVerifier.verify(pem, signed, cipher) }.getOrDefault(false)
        if (!valid) {
            return SignatureCheck(
                DiaryAudit.Signature.NOT_VERIFIED,
                row.keyId,
                "the signature does not verify against the pinned key",
            )
        }
        // The signature is over the envelope, and the envelope names the body it was issued
        // for. A body swapped in beside a valid envelope would otherwise pass every check
        // here while being no policy anyone signed.
        if (row.envelopeVersion == PolicyAcceptance.ENVELOPE_V2) {
            val named =
                (PolicyEnvelopeV2.parsePolicy(row.signedPayload.orEmpty()) as? PolicyEnvelopeV2.Parsed.Policy)
                    ?.envelope
                    ?.bodySha256
            if (named != null && !named.equals(DiaryAudit.sha256(row.body), ignoreCase = true)) {
                return SignatureCheck(
                    DiaryAudit.Signature.NOT_VERIFIED,
                    row.keyId,
                    "the body stored beside the signature is not the one the envelope names",
                )
            }
        }
        return SignatureCheck(DiaryAudit.Signature.VERIFIED, row.keyId, null)
    }

    /**
     * A receipt payload's signature, checked against this phone's enrolled key.
     *
     * Two receipt types carry one. The overflow summary is fully reconstructable from its own
     * payload (`evicted`, `kept`, `local_seq`, `observed_at`, `signed_event_id`), so it is
     * verified. The quarantine summary signs a digest over the whole set of letters, and the
     * payload only names the first few ids -- the set cannot be rebuilt from the row, so it is
     * reported as [DiaryAudit.Signature.UNCHECKABLE] rather than guessed at. Neither answer
     * reads the payload's `key_fingerprint` claim as the key: the PEM comes from the caller.
     */
    fun receipt(
        payload: JsonObject,
        deviceKeyPem: String?,
    ): SignatureCheck? {
        val signature = payload.text("signature") ?: return null
        val claimed = payload.text("key_fingerprint").orEmpty()
        if (deviceKeyPem == null) {
            return SignatureCheck(
                DiaryAudit.Signature.KEY_UNKNOWN,
                claimed,
                "this phone's own key is not readable",
            )
        }
        val signed =
            when {
                payload.containsKey("evicted") ->
                    QueueOverflow.signedText(
                        eventId = payload.text("signed_event_id").orEmpty(),
                        observedAt = payload.text("observed_at").orEmpty(),
                        localSeq = payload.long("local_seq") ?: 0L,
                        evicted = payload.int("evicted") ?: 0,
                        kept = payload.int("kept") ?: 0,
                    )
                payload.containsKey("count") ->
                    return SignatureCheck(
                        DiaryAudit.Signature.UNCHECKABLE,
                        claimed,
                        "the receipt signs a digest over rows it does not all name",
                    )
                else -> return null
            }
        val cipher = runCatching { Base64.getDecoder().decode(signature) }.getOrNull()
        if (cipher == null || cipher.size != SIGNATURE_BYTES) {
            return SignatureCheck(
                DiaryAudit.Signature.NOT_VERIFIED,
                claimed,
                "the signature is not a 64-byte Ed25519 signature",
            )
        }
        val valid = runCatching { PolicyVerifier.verify(deviceKeyPem, signed, cipher) }.getOrDefault(false)
        return if (valid) {
            SignatureCheck(DiaryAudit.Signature.VERIFIED, claimed, null)
        } else {
            SignatureCheck(
                DiaryAudit.Signature.NOT_VERIFIED,
                claimed,
                "the signature does not verify against this phone's key",
            )
        }
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? = text(key)?.toIntOrNull()

    private fun JsonObject.long(key: String): Long? = text(key)?.toLongOrNull()
}
