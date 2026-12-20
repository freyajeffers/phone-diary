package com.jeffers.phonediary.admin

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * The whole Rekor chain, exercised the way the phone uses it (R9-CR-03, R10-03).
 *
 * The positive case is a real one: an EC P-256 key generated for the test, a canonical SET signed
 * with it, a real RFC 6962 tree built from eight leaves, and the audit path for the leaf that
 * carries this device's wipe digest. Nothing is stubbed — if the verifier's canonicalisation, its
 * signature check or its Merkle arithmetic is wrong, this test fails.
 */
class RekorVerifierTest {
    private val nowSeconds = 1_796_745_600L
    private val deviceId = "3c39c710-d3d8-4580-bc4f-c347e2ccad24"
    private val commandId = "9b6f7c1e-0f3b-4a6b-8f1d-2a5c7e9d1b3f"

    private class Fixture(
        val proof: RekorVerifier.Proof,
        val spkiBase64: String,
        val logIdHex: String,
        val expectedSubjectDigest: String,
        val signingKey: KeyPair,
    ) {
        /** The fixture's own key and id, which agree with each other by construction. */
        val pin: RekorVerifier.Pin get() = RekorVerifier.Pin(spkiBase64, logIdHex)
    }

    private fun fixture(
        integratedTime: Long = nowSeconds,
        bodyDigestOverride: String? = null,
        logIndex: Int = 3,
        leafCount: Int = 8,
    ): Fixture {
        val keys = ecKeyPair()
        val spki = keys.public.encoded
        val logId = hex(sha256(spki))
        val subject = bodyDigestOverride ?: RekorVerifier.wipeSubjectDigest(deviceId, commandId)
        val body = hashedRekord(subject)
        val bodyBase64 = Base64.getEncoder().encodeToString(body)

        val set = canonicalSet(bodyBase64, logId, logIndex.toLong(), integratedTime)
        val signature = sign(keys, set)

        val leaves =
            (0 until leafCount).map { index ->
                if (index == logIndex) body else "other-entry-$index".toByteArray()
            }
        val path = auditPath(logIndex, leaves).map(::hex)
        val root = hex(mth(leaves))

        return Fixture(
            proof =
                RekorVerifier.Proof(
                    logIdHex = logId,
                    logIndex = logIndex.toLong(),
                    treeSize = leafCount.toLong(),
                    integratedTime = integratedTime,
                    bodyBase64 = bodyBase64,
                    setPayload = set,
                    setSignatureBase64 = Base64.getEncoder().encodeToString(signature),
                    inclusionHashesHex = path,
                    rootHashHex = root,
                ),
            spkiBase64 = Base64.getEncoder().encodeToString(spki),
            logIdHex = logId,
            expectedSubjectDigest = subject,
            signingKey = keys,
        )
    }

    private fun refusal(
        fixture: Fixture,
        now: Long = nowSeconds,
    ): String? =
        RekorVerifier.refusalAgainstFixturePin(
            proof = fixture.proof,
            expectedSubjectDigest = fixture.expectedSubjectDigest,
            nowEpochSeconds = now,
            pin = fixture.pin,
        )

    @Test
    fun `the compiled-in log id is the hash of the compiled-in key`() {
        assertTrue(RekorVerifier.logIdMatchesSpki())
        assertEquals(
            RekorVerifier.LOG_ID_HEX,
            "c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d",
        )
    }

    @Test
    fun `a well-formed proof verifies`() {
        assertNull(refusal(fixture()))
    }

    @Test
    fun `an entry older than an hour is stale`() {
        assertEquals(
            "rekor_entry_not_fresh",
            refusal(fixture(integratedTime = nowSeconds - 7_200L)),
        )
    }

    @Test
    fun `an entry dated well into the future is refused`() {
        assertEquals(
            "rekor_entry_not_fresh",
            refusal(fixture(integratedTime = nowSeconds + 3_600L), now = nowSeconds),
        )
    }

    @Test
    fun `a proof for another device or command does not verify`() {
        val base = fixture()
        // The log entry is well formed and correctly included; it is just about something else.
        val mismatch =
            RekorVerifier.refusalAgainstFixturePin(
                proof = base.proof,
                expectedSubjectDigest = RekorVerifier.wipeSubjectDigest(deviceId, "another-command"),
                nowEpochSeconds = nowSeconds,
                pin = base.pin,
            )

        assertEquals("rekor_body_is_not_this_action", mismatch)
        assertNull(refusal(base))
    }

    @Test
    fun `a proof whose inclusion path was tampered with is refused`() {
        val base = fixture()
        val tampered =
            base.proof.copy(
                inclusionHashesHex = base.proof.inclusionHashesHex.dropLast(1) + "22".repeat(32),
            )

        assertEquals(
            "rekor_inclusion_proof_invalid",
            RekorVerifier.refusalAgainstFixturePin(
                proof = tampered,
                expectedSubjectDigest = base.expectedSubjectDigest,
                nowEpochSeconds = nowSeconds,
                pin = base.pin,
            ),
        )
    }

    @Test
    fun `a SET signed by another key is refused`() {
        val base = fixture()
        // The entry claims the fixture's log (same id, same envelope, same tree) but the statement
        // the log is supposed to have signed was signed by a key that is not that log's.
        val otherKey = ecKeyPair()
        val forged =
            base.proof.copy(
                setSignatureBase64 = Base64.getEncoder().encodeToString(sign(otherKey, base.proof.setPayload)),
            )

        assertEquals(
            "rekor_set_signature_invalid",
            RekorVerifier.refusalAgainstFixturePin(
                proof = forged,
                expectedSubjectDigest = base.expectedSubjectDigest,
                nowEpochSeconds = nowSeconds,
                pin = base.pin,
            ),
        )
    }

    @Test
    fun `a SET that is not in canonical form is refused`() {
        val base = fixture()
        val padded = " " + String(base.proof.setPayload, Charsets.UTF_8)
        val rearranged =
            String(base.proof.setPayload, Charsets.UTF_8)
                .replace("{\"", "{\n \"")

        assertEquals(
            "rekor_set_not_canonical",
            RekorVerifier.refusalAgainstFixturePin(
                proof = base.proof.copy(setPayload = padded.toByteArray()),
                expectedSubjectDigest = base.expectedSubjectDigest,
                nowEpochSeconds = nowSeconds,
                pin = base.pin,
            ),
        )
        assertEquals(
            "rekor_set_not_canonical",
            RekorVerifier.refusalAgainstFixturePin(
                proof = base.proof.copy(setPayload = rearranged.toByteArray()),
                expectedSubjectDigest = base.expectedSubjectDigest,
                nowEpochSeconds = nowSeconds,
                pin = base.pin,
            ),
        )
    }

    @Test
    fun `a SET whose body disagrees with the envelope is refused`() {
        val base = fixture()

        assertEquals(
            "rekor_set_body_differs_from_envelope",
            RekorVerifier.refusalAgainstFixturePin(
                proof = base.proof.copy(bodyBase64 = Base64.getEncoder().encodeToString("other".toByteArray())),
                expectedSubjectDigest = base.expectedSubjectDigest,
                nowEpochSeconds = nowSeconds,
                pin = base.pin,
            ),
        )
    }

    @Test
    fun `a proof from another log is refused before anything is parsed`() {
        val base = fixture()

        assertEquals(
            "rekor_log_id_not_pinned",
            RekorVerifier.refusalAgainstFixturePin(
                proof = base.proof.copy(logIdHex = "00".repeat(32)),
                expectedSubjectDigest = base.expectedSubjectDigest,
                nowEpochSeconds = nowSeconds,
                pin = base.pin,
            ),
        )
    }

    @Test
    fun `a pin whose id is not the hash of its key is refused`() {
        val base = fixture()
        val pairOfStrangers =
            RekorVerifier.Pin(
                spkiDerBase64 = base.spkiBase64,
                logIdHex = "00".repeat(32),
            )

        // A log id is the hash of the log key, so these two describe no log at all. Refusing here
        // means an override cannot be made to "verify" by pairing a convenient key with a
        // convenient id.
        assertEquals(
            "rekor_pin_inconsistent",
            RekorVerifier.refusalAgainstFixturePin(
                proof = base.proof,
                expectedSubjectDigest = base.expectedSubjectDigest,
                nowEpochSeconds = nowSeconds,
                pin = pairOfStrangers,
            ),
        )
    }

    @Test
    fun `the phone's own entry point verifies against the compiled-in log only`() {
        val base = fixture()

        // The fixture is a perfectly valid proof — of a tree in a log the phone has never heard
        // of. `refusal()` takes no key, so the only answer it can give here is refusal.
        assertEquals(
            "rekor_log_id_not_pinned",
            RekorVerifier.refusal(
                proof = base.proof,
                expectedSubjectDigest = base.expectedSubjectDigest,
                nowEpochSeconds = nowSeconds,
            ),
        )
    }

    @Test
    fun `non power of two trees verify with the RFC 6962 audit path`() {
        val base = fixture(logIndex = 2, leafCount = 5)

        assertNull(refusal(base))
    }

    @Test
    fun `a signed tree head must match the inclusion proof`() {
        val base = fixture()
        val payload = RekorTransparency.treeHeadPayload(base.proof.treeSize, base.proof.rootHashHex)
        val treeHead =
            RekorTransparency.SignedTreeHead(
                treeSize = base.proof.treeSize,
                rootHashHex = base.proof.rootHashHex,
                signedPayload = payload,
                signatureBase64 = Base64.getEncoder().encodeToString(sign(base.signingKey, payload)),
            )

        assertEquals(null, RekorTransparency.verifyInclusion(base.proof, treeHead, base.pin))
    }

    @Test
    fun `a tampered tree head signature is refused`() {
        val base = fixture()
        val payload = RekorTransparency.treeHeadPayload(base.proof.treeSize, base.proof.rootHashHex)
        val treeHead =
            RekorTransparency.SignedTreeHead(
                treeSize = base.proof.treeSize,
                rootHashHex = base.proof.rootHashHex,
                signedPayload = payload,
                signatureBase64 = Base64.getEncoder().encodeToString(sign(ecKeyPair(), payload)),
            )

        assertEquals("rekor_tree_head_signature_invalid", RekorTransparency.verifyInclusion(base.proof, treeHead, base.pin))
    }

    @Test
    fun `a mismatched signed tree head is refused`() {
        val base = fixture()
        val treeHead =
            RekorTransparency.SignedTreeHead(
                treeSize = base.proof.treeSize,
                rootHashHex = "11".repeat(32),
                signedPayload = RekorTransparency.treeHeadPayload(base.proof.treeSize, "11".repeat(32)),
                signatureBase64 =
                    Base64.getEncoder().encodeToString(
                        sign(
                            base.signingKey,
                            RekorTransparency.treeHeadPayload(base.proof.treeSize, "11".repeat(32)),
                        ),
                    ),
            )

        assertEquals("rekor_tree_head_root_mismatch", RekorTransparency.verifyInclusion(base.proof, treeHead, base.pin))
    }

    @Test
    fun `the recorded digest is read out of a hashedrekord body`() {
        val subject = RekorVerifier.wipeSubjectDigest(deviceId, commandId)

        assertEquals(subject, RekorVerifier.recordedDigest(hashedRekord(subject)))
        assertEquals(null, RekorVerifier.recordedDigest("{\"kind\":\"intoto\"}".toByteArray()))
        assertEquals(null, RekorVerifier.recordedDigest("not json".toByteArray()))
    }

    @Test
    fun `the wipe subject binds the device and the command`() {
        val subject = RekorVerifier.wipeSubjectDigest(deviceId, commandId)

        assertEquals(64, subject.length)
        assertTrue(subject.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' })
        assertEquals(false, subject == RekorVerifier.wipeSubjectDigest(deviceId, "another-command"))
    }

    // --- helpers -----------------------------------------------------------------------------

    private fun ecKeyPair(): KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()

    private fun hashedRekord(subjectDigest: String): ByteArray =
        """
        {"apiVersion":"0.0.1","kind":"hashedrekord","spec":{"data":{"hash":{"algorithm":"sha256","value":"$subjectDigest"}},"signature":{"content":"c2ln","publicKey":{"content":"a2V5"}}}}
        """.trimIndent().toByteArray()

    private fun canonicalSet(
        bodyBase64: String,
        logId: String,
        logIndex: Long,
        integratedTime: Long,
    ): ByteArray {
        val set: JsonObject =
            buildJsonObject {
                put("body", bodyBase64)
                put("integratedTime", integratedTime)
                put("logID", logId)
                put("logIndex", logIndex)
            }
        return JcsCanonical.canonicalize(set).toByteArray()
    }

    private fun sign(
        keys: KeyPair,
        payload: ByteArray,
    ): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(payload)
            sign()
        }

    private fun mth(leaves: List<ByteArray>): ByteArray {
        if (leaves.size == 1) return Rfc6962.leafHash(leaves[0])
        var split = 1
        while (split * 2 < leaves.size) split *= 2
        return Rfc6962.nodeHash(mth(leaves.subList(0, split)), mth(leaves.subList(split, leaves.size)))
    }

    private fun auditPath(
        leafIndex: Int,
        leaves: List<ByteArray>,
    ): List<ByteArray> {
        if (leaves.size == 1) return emptyList()
        var split = 1
        while (split * 2 < leaves.size) split *= 2
        return if (leafIndex < split) {
            auditPath(leafIndex, leaves.subList(0, split)) + mth(leaves.subList(split, leaves.size))
        } else {
            auditPath(leafIndex - split, leaves.subList(split, leaves.size)) + mth(leaves.subList(0, split))
        }
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(bytes: ByteArray): String = Rfc6962.toHex(bytes)
}
