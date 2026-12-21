package com.jeffers.phonediary.admin

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Public client-side API for authenticating Rekor SETs and signed tree heads. */
object RekorTransparency {
    data class SignedTreeHead(
        val treeSize: Long,
        val rootHashHex: String,
        val signedPayload: ByteArray,
        val signatureBase64: String,
    )

    /** Build the deterministic JSON payload used by local callers that do not use a checkpoint codec. */
    fun treeHeadPayload(
        treeSize: Long,
        rootHashHex: String,
    ): ByteArray =
        JcsCanonical
            .canonicalize(
                buildJsonObject {
                    put("rootHash", rootHashHex.lowercase())
                    put("treeSize", treeSize)
                },
            ).toByteArray(Charsets.UTF_8)

    fun verifySet(proof: RekorVerifier.Proof): Boolean =
        RekorSet.verdict(
            proof,
            decodeBody(proof.bodyBase64) ?: return false,
            RekorVerifier.PINNED.spkiDerBase64,
        ) == null

    /**
     * Test seam for a fixture log key; production callers use the overload without [pin] so the
     * phone never verifies against a key it was handed.
     */
    fun verifySet(
        proof: RekorVerifier.Proof,
        pin: RekorVerifier.Pin,
    ): Boolean =
        RekorSet.verdict(
            proof,
            decodeBody(proof.bodyBase64) ?: return false,
            pin.spkiDerBase64,
        ) == null

    fun verifyInclusion(
        proof: RekorVerifier.Proof,
        treeHead: SignedTreeHead,
    ): String? = verifyInclusion(proof, treeHead, RekorVerifier.PINNED)

    /** Test seam for generated keys; production callers use the overload without [pin]. */
    @Suppress("ReturnCount")
    fun verifyInclusion(
        proof: RekorVerifier.Proof,
        treeHead: SignedTreeHead,
        pin: RekorVerifier.Pin,
    ): String? {
        if (!pin.agrees()) return "rekor_pin_inconsistent"
        if (!proof.logIdHex.equals(pin.logIdHex, ignoreCase = true)) return "rekor_log_id_not_pinned"
        val root = Rfc6962.hexToBytes(treeHead.rootHashHex) ?: return "rekor_tree_head_root_malformed"
        if (treeHead.treeSize <= 0L || treeHead.treeSize != proof.treeSize) return "rekor_tree_head_size_mismatch"
        if (!verifySignature(pin.spkiDerBase64, treeHead.signedPayload, treeHead.signatureBase64)) {
            return "rekor_tree_head_signature_invalid"
        }
        if (!root.contentEquals(Rfc6962.hexToBytes(proof.rootHashHex) ?: return "rekor_root_malformed")) {
            return "rekor_tree_head_root_mismatch"
        }
        val body = decodeBody(proof.bodyBase64) ?: return "rekor_body_not_base64"
        val path = proof.inclusionHashesHex.map { Rfc6962.hexToBytes(it) ?: return "rekor_proof_path_malformed" }
        return if (Rfc6962.verifyInclusion(body, proof.logIndex, proof.treeSize, path, root)) {
            null
        } else {
            "rekor_inclusion_proof_invalid"
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun verifySignature(
        spkiDerBase64: String,
        payload: ByteArray,
        signatureBase64: String,
    ): Boolean =
        try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(
                    KeyFactory.getInstance("EC").generatePublic(
                        X509EncodedKeySpec(Base64.getDecoder().decode(spkiDerBase64)),
                    ),
                )
                update(payload)
                verify(Base64.getDecoder().decode(signatureBase64))
            }
        } catch (ignored: RuntimeException) {
            false
        } catch (ignored: GeneralSecurityException) {
            false
        }

    private fun decodeBody(bodyBase64: String): ByteArray? =
        runCatching {
            Base64.getDecoder().decode(bodyBase64)
        }.getOrNull()
}
