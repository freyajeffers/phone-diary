package com.jeffers.phonediary.admin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * The signed entry (the SET) half of a Rekor entry: parse it, re-canonicalise it, verify it.
 *
 * It lives beside [RekorVerifier] rather than inside it because the two halves fail differently
 * and are worth reading separately: this one answers *did the log sign exactly these bytes*, and
 * [RekorVerifier] answers *is that entry this action's, in a tree the log published, recently*.
 */
internal object RekorSet {
    private val json = Json { ignoreUnknownKeys = false }

    /**
     * Verifies the SET in [RekorVerifier.Proof] against the compiled-in log key.
     *
     * The canonical round-trip is the load-bearing check. A SET is signed over its RFC 8785
     * canonical form, so if re-canonicalising what the phone parsed does not reproduce the bytes
     * that were signed, then the fields read afterwards are not necessarily the fields that the
     * signature covers — a whitespace change, an extra key or a re-ordered object all land here
     * as `rekor_set_not_canonical` rather than being treated as harmless formatting.
     *
     * @return null when the SET verifies, or the name of the first failed check.
     */
    @Suppress("ReturnCount", "TooGenericExceptionCaught") // one named refusal per check; any failure is a refusal
    fun verdict(
        proof: RekorVerifier.Proof,
        body: ByteArray,
        pinnedSpkiDerBase64: String,
    ): String? =
        try {
            val raw = String(proof.setPayload, Charsets.UTF_8)
            val parsed = json.parseToJsonElement(raw).jsonObject
            if (JcsCanonical.canonicalize(parsed) != raw) return "rekor_set_not_canonical"
            val logIndex = parsed["logIndex"]?.jsonPrimitive?.longOrNull ?: return "rekor_set_without_log_index"
            val integratedTime =
                parsed["integratedTime"]?.jsonPrimitive?.longOrNull
                    ?: return "rekor_set_without_integrated_time"
            if (logIndex != proof.logIndex || integratedTime != proof.integratedTime) {
                return "rekor_set_disagrees_with_envelope"
            }
            if (parsed["body"]?.jsonPrimitive?.contentOrNull != proof.bodyBase64) {
                return "rekor_set_body_differs_from_envelope"
            }
            if (parsed["logID"]?.jsonPrimitive?.contentOrNull?.equals(proof.logIdHex, true) != true) {
                return "rekor_set_log_id_differs_from_envelope"
            }
            // The Merkle leaf is the body itself; the inclusion check in RekorVerifier is what
            // proves the log committed to it, so this only refuses an empty record.
            if (body.isEmpty()) return "rekor_set_body_empty"
            if (!signatureValid(pinnedSpkiDerBase64, proof.setPayload, proof.setSignatureBase64)) {
                return "rekor_set_signature_invalid"
            }
            null
        } catch (ignored: RuntimeException) {
            "rekor_set_unreadable"
        } catch (ignored: GeneralSecurityException) {
            "rekor_set_unreadable"
        }

    @Suppress("TooGenericExceptionCaught") // an unreadable key or signature is a refusal
    private fun signatureValid(
        spkiDerBase64: String,
        payload: ByteArray,
        signatureBase64: String,
    ): Boolean =
        try {
            val signature = Signature.getInstance("SHA256withECDSA")
            signature.initVerify(publicKey(spkiDerBase64))
            signature.update(payload)
            signature.verify(Base64.getDecoder().decode(signatureBase64))
        } catch (ignored: RuntimeException) {
            false
        } catch (ignored: GeneralSecurityException) {
            false
        }

    @Suppress("TooGenericExceptionCaught") // an unreadable SPKI is a refusal, not a crash
    private fun publicKey(spkiDerBase64: String): PublicKey =
        KeyFactory
            .getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(spkiDerBase64)))
}
