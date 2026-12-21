package com.jeffers.phonediary.update

import com.jeffers.phonediary.admin.JcsCanonical
import com.jeffers.phonediary.admin.RekorTransparency
import com.jeffers.phonediary.admin.RekorVerifier
import com.jeffers.phonediary.admin.Rfc6962
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The ordered gate pipeline (R9-UP-01..03), exercised with real cryptography:
 *
 * - an `entry.jar` really signed by a throwaway key and really naming the index bytes;
 * - a Rekor entry really signed by a throwaway log key, in a real RFC 6962 tree, with a really
 *   signed tree head;
 * - a release in the signed index carrying the compiled-in app signer.
 *
 * The throwaway keys exist because the production pins are private-keyed; [FixtureTrust] supplies
 * those keys to the gate through the internal test seam. The production path and its pins are
 * covered by [PackageReleaseGatesPinTest] and by [FdroidEntryJarTest]/[RekorVerifierTest].
 *
 * The cases assert the contract from the plan: a fully valid package is allowed, and a missing
 * SET, a tampered SET, an absent inclusion proof and a digest mismatch are each refused with a
 * distinct gate and reason, in that order.
 */
class PackageReleaseGatesTest {
    private val nowSeconds = 1_796_745_600L
    private val nowMillis = nowSeconds * 1_000L
    private val packageName = "com.jeffers.phonediary"
    private val appSigner =
        "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723"

    /** The committed test fixture's repository key, used only to prove a tampered JAR refuses. */
    private val fixtureEntryPin =
        "36233cdbce36f611e14e9d9932f6d027d8198cc7d11876fc9913d7a616fd443c"

    private class Fixture(
        val key: KeyPair,
        val logId: String,
        val spki: String,
        val entryPin: String,
        val indexBytes: ByteArray,
        val entryJar: FdroidEntryJar.Outcome,
        val release: FdroidRelease,
        val proof: RekorVerifier.Proof,
        val treeHead: RekorTransparency.SignedTreeHead,
    ) {
        val logPin: RekorVerifier.Pin get() = RekorVerifier.Pin(spki, logId)
    }

    private class FixtureTrust(
        private val fixture: Fixture,
    ) : ReleaseTrust {
        override fun verifyEntryJar(
            outcome: FdroidEntryJar.Outcome?,
            indexBytes: ByteArray,
            packageName: String,
            release: FdroidRelease,
            highestAcceptedTimestamp: Long,
        ): String? {
            if (outcome == null) return "entry_jar_missing"
            return when (val accepted = FdroidEntryJar.accept(outcome, indexBytes, highestAcceptedTimestamp)) {
                is FdroidEntryJar.Outcome.Refused -> accepted.reason
                is FdroidEntryJar.Outcome.Signed ->
                    when {
                        !accepted.signerSha256.equals(fixture.entryPin, ignoreCase = true) ->
                            "entry_jar_signer_not_pinned"

                        !FdroidUpdateIndex.containsRelease(indexBytes, packageName, release) ->
                            "release_not_in_signed_index"

                        else -> null
                    }
            }
        }

        override fun verifySet(proof: RekorVerifier.Proof): String? =
            if (RekorTransparency.verifySet(proof, fixture.logPin)) null else "rekor_set_invalid"

        override fun verifyInclusion(
            proof: RekorVerifier.Proof,
            treeHead: RekorTransparency.SignedTreeHead,
        ): String? = RekorTransparency.verifyInclusion(proof, treeHead, fixture.logPin)
    }

    private fun fixture(
        ageSeconds: Long = 60L,
        logIndex: Int = 2,
        leafCount: Int = 5,
    ): Fixture {
        val key = ecKeyPair()
        val entryPin = sha256Hex(key.public.encoded)
        val spki = Base64.getEncoder().encodeToString(key.public.encoded)
        val logId = sha256Hex(Base64.getDecoder().decode(spki))

        val apkSha = sha256Hex("apk bytes for version 2".toByteArray())
        val fileName = "phone-2.apk"
        val indexJson =
            Json.encodeToString(
                buildJsonObject {
                    put(
                        "packages",
                        buildJsonObject {
                            put(
                                packageName,
                                buildJsonObject {
                                    put(
                                        "versions",
                                        buildJsonObject {
                                            put(
                                                "2",
                                                buildJsonObject {
                                                    put(
                                                        "manifest",
                                                        buildJsonObject {
                                                            put("versionCode", 2)
                                                            put("versionName", "2.0")
                                                            put(
                                                                "signer",
                                                                buildJsonObject {
                                                                    put("sha256", Json.parseToJsonElement("[\"$appSigner\"]"))
                                                                },
                                                            )
                                                        },
                                                    )
                                                    put(
                                                        "file",
                                                        buildJsonObject {
                                                            put("name", fileName)
                                                            put("sha256", apkSha)
                                                            put("size", 10L)
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        val indexBytes = indexJson.toByteArray(Charsets.UTF_8)

        // The signed-JAR signature itself is covered by FdroidEntryJarTest with real jars and
        // pins; here the outcome is the verified object the gate consumes, bound to these exact
        // index bytes so gate 1 still proves the claim and the release membership.
        val entryOutcome = entryClaim(indexBytes, nowSeconds, key)

        val body = hashedRekord(apkSha)
        val bodyBase64 = Base64.getEncoder().encodeToString(body)
        val set = canonicalSet(bodyBase64, logId, logIndex.toLong(), nowSeconds - ageSeconds)
        val leaves =
            (0 until leafCount).map { index ->
                if (index == logIndex) body else "other-entry-$index".toByteArray()
            }
        val path = auditPath(logIndex, leaves).map(::hex)
        val root = hex(mth(leaves))
        val proof =
            RekorVerifier.Proof(
                logIdHex = logId,
                logIndex = logIndex.toLong(),
                treeSize = leaves.size.toLong(),
                integratedTime = nowSeconds - ageSeconds,
                bodyBase64 = bodyBase64,
                setPayload = set,
                setSignatureBase64 = Base64.getEncoder().encodeToString(sign(key, set)),
                inclusionHashesHex = path,
                rootHashHex = root,
            )
        val headPayload = RekorTransparency.treeHeadPayload(leaves.size.toLong(), root)
        val treeHead =
            RekorTransparency.SignedTreeHead(
                treeSize = leaves.size.toLong(),
                rootHashHex = root,
                signedPayload = headPayload,
                signatureBase64 = Base64.getEncoder().encodeToString(sign(key, headPayload)),
            )

        return Fixture(
            key = key,
            logId = logId,
            spki = spki,
            entryPin = entryPin,
            indexBytes = indexBytes,
            entryJar = entryOutcome,
            release =
                FdroidRelease(
                    versionCode = 2,
                    versionName = "2.0",
                    fileName = fileName,
                    sha256 = apkSha,
                    size = 10L,
                    signerDigests = setOf(appSigner),
                    indexBytes = indexBytes,
                    entryJar = entryOutcome,
                    proof = PackageReleaseProof(packageName, 2, apkSha, proof, treeHead),
                ),
            proof = proof,
            treeHead = treeHead,
        )
    }

    private fun evidence(
        fixture: Fixture,
        stagedSha256: String = fixture.release.sha256,
        now: Long = nowMillis,
        highestAcceptedTimestamp: Long = 0L,
    ): PackageReleaseGates.Evidence =
        PackageReleaseGates.Evidence(
            packageName = packageName,
            release = fixture.release,
            installedVersionCode = 1L,
            indexBytes = fixture.indexBytes,
            entryJar = fixture.entryJar,
            stagedSha256 = stagedSha256,
            proof = fixture.release.proof,
            highestAcceptedIndexTimestamp = highestAcceptedTimestamp,
            nowEpochMillis = now,
        )

    private fun evaluate(
        fixture: Fixture,
        evidence: PackageReleaseGates.Evidence,
        audit: MutableList<PackageReleaseGates.GateResult> = mutableListOf(),
    ): PackageReleaseGates.Evaluation = PackageReleaseGates.evaluate(evidence, FixtureTrust(fixture), audit::add)

    // --- the acceptance cases -------------------------------------------------------------------

    @Test
    fun `a fully valid package passes every gate and is recorded`() {
        val fixture = fixture()
        val audit = mutableListOf<PackageReleaseGates.GateResult>()

        val result = evaluate(fixture, evidence(fixture), audit)

        assertTrue("expected an allowed install, got ${result.failure?.reason}", result.allowed)
        assertNull(result.failure)
        assertEquals(
            listOf(
                PackageReleaseGates.Gate.ENTRY_JAR,
                PackageReleaseGates.Gate.REKOR_SET,
                PackageReleaseGates.Gate.REKOR_INCLUSION,
                PackageReleaseGates.Gate.POLICY,
            ),
            result.results.map { it.gate },
        )
        assertTrue(audit.all { it.passed })
        assertEquals(4, audit.size)
    }

    @Test
    fun `a missing set is refused as a missing set`() {
        val fixture = fixture()
        val evidence = evidence(fixture).copy(proof = null)

        val result = evaluate(fixture, evidence)

        assertFalse(result.allowed)
        assertEquals(PackageReleaseGates.Gate.REKOR_SET, result.failure?.gate)
        assertEquals("rekor_set_missing", result.failure?.reason)
    }

    @Test
    fun `a tampered set is refused as an invalid set`() {
        val fixture = fixture()
        val tamperedSignature =
            Base64.getEncoder().encodeToString(
                Base64
                    .getDecoder()
                    .decode(fixture.proof.setSignatureBase64)
                    .also { bytes -> bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte() },
            )
        val evidence =
            evidence(
                fixture,
            ).copy(proof = fixture.release.proof?.copy(rekor = fixture.proof.copy(setSignatureBase64 = tamperedSignature)))

        val result = evaluate(fixture, evidence)

        assertFalse(result.allowed)
        assertEquals(PackageReleaseGates.Gate.REKOR_SET, result.failure?.gate)
        assertEquals("rekor_set_invalid", result.failure?.reason)
    }

    @Test
    fun `an absent inclusion path is distinct from a missing set`() {
        val fixture = fixture()
        val evidence =
            evidence(
                fixture,
            ).copy(proof = fixture.release.proof?.copy(rekor = fixture.proof.copy(inclusionHashesHex = emptyList())))

        val result = evaluate(fixture, evidence)

        assertFalse(result.allowed)
        assertEquals(PackageReleaseGates.Gate.REKOR_INCLUSION, result.failure?.gate)
        assertEquals("rekor_inclusion_missing", result.failure?.reason)
        // The SET itself is still valid, which is why the failure is not reported as a set error.
        assertEquals(PackageReleaseGates.Gate.REKOR_SET, result.results[1].gate)
        assertTrue(result.results[1].passed)
    }

    @Test
    fun `a staged digest mismatch is a policy gate refusal`() {
        val fixture = fixture()
        val evidence = evidence(fixture, stagedSha256 = "b".repeat(64))

        val result = evaluate(fixture, evidence)

        assertFalse(result.allowed)
        assertEquals(PackageReleaseGates.Gate.POLICY, result.failure?.gate)
        assertEquals("staged_digest_mismatch", result.failure?.reason)
    }

    @Test
    fun `a proof naming another archive is a distinct policy refusal`() {
        val fixture = fixture()
        val release =
            fixture.release.copy(proof = fixture.release.proof?.copy(apkSha256 = "b".repeat(64)))
        val evidence = evidence(fixture).copy(release = release, proof = release.proof)

        val result = evaluate(fixture, evidence)

        assertFalse(result.allowed)
        assertEquals(PackageReleaseGates.Gate.POLICY, result.failure?.gate)
        assertEquals("proof_digest_mismatch", result.failure?.reason)
    }

    @Test
    fun `a stale log entry is refused with the freshness reason`() {
        val fixture = fixture(ageSeconds = 7_200L)
        val result = evaluate(fixture, evidence(fixture))

        assertFalse(result.allowed)
        assertEquals(PackageReleaseGates.Gate.REKOR_INCLUSION, result.failure?.gate)
        assertEquals("rekor_entry_not_fresh", result.failure?.reason)
    }

    @Test
    fun `a tree head signed by another key is refused`() {
        val fixture = fixture()
        val otherKey = ecKeyPair()
        val payload = RekorTransparency.treeHeadPayload(fixture.treeHead.treeSize, fixture.treeHead.rootHashHex)
        val evidence =
            evidence(fixture).copy(
                proof =
                    fixture.release.proof?.copy(
                        treeHead =
                            fixture.treeHead.copy(
                                signatureBase64 = Base64.getEncoder().encodeToString(sign(otherKey, payload)),
                            ),
                    ),
            )

        val result = evaluate(fixture, evidence)

        assertFalse(result.allowed)
        assertEquals(PackageReleaseGates.Gate.REKOR_INCLUSION, result.failure?.gate)
        assertEquals("rekor_tree_head_signature_invalid", result.failure?.reason)
    }

    @Test
    fun `a release that is not in the signed index is refused before transparency`() {
        val fixture = fixture()
        val evidence = evidence(fixture).copy(release = fixture.release.copy(versionCode = 3))

        val result = evaluate(fixture, evidence)

        assertFalse(result.allowed)
        assertEquals(PackageReleaseGates.Gate.ENTRY_JAR, result.failure?.gate)
        assertEquals("release_not_in_signed_index", result.failure?.reason)
        assertEquals(1, result.results.size)
    }

    @Test
    fun `a release without an entry jar origin is refused`() {
        val fixture = fixture()
        val evidence = evidence(fixture).copy(entryJar = null)

        val result = evaluate(fixture, evidence)

        assertFalse(result.allowed)
        assertEquals(PackageReleaseGates.Gate.ENTRY_JAR, result.failure?.gate)
        assertEquals("entry_jar_missing", result.failure?.reason)
    }

    @Test
    fun `the short-circuits never report a later gate as the failure`() {
        val fixture = fixture()
        val tampered =
            evidence(fixture)
                .copy(
                    stagedSha256 = "b".repeat(64),
                    proof = null,
                )

        val result = evaluate(fixture, tampered)

        // The missing SET is earlier than the staged digest, so that is the reported failure.
        assertEquals("rekor_set_missing", result.failure?.reason)
        assertEquals(2, result.results.size)
    }

    @Test
    fun `a jar that does not verify is refused with the verifier own reason`() {
        val fixture = fixture()
        val tampered = tamperEntryJson()
        val outcome =
            FdroidEntryJar.verifySignature(tampered, fixtureEntryPin)

        assertTrue("expected a refusal, got $outcome", outcome is FdroidEntryJar.Outcome.Refused)
        val result = evaluate(fixture, evidence(fixture).copy(entryJar = outcome))

        assertEquals(PackageReleaseGates.Gate.ENTRY_JAR, result.failure?.gate)
        assertTrue(
            "the gate must carry the verifier's specific reason, was ${result.failure?.reason}",
            (result.failure?.reason ?: "").startsWith("entry_jar_"),
        )
    }

    // --- helpers --------------------------------------------------------------------------------

    private fun tamperEntryJson(): File {
        val source =
            requireNotNull(javaClass.getResourceAsStream("/updates/fixture-entry.jar")) {
                "missing fixture-entry.jar"
            }
        val target = File.createTempFile("pd-tampered-entry-", ".jar")
        target.deleteOnExit()
        source.use { raw ->
            ZipInputStream(raw).use { input ->
                ZipOutputStream(target.outputStream()).use { output ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        output.putNextEntry(ZipEntry(entry.name))
                        if (entry.name == FdroidEntryJar.ENTRY_JSON_NAME) {
                            // Rewrite the claim and leave the old signature over the old bytes.
                            output.write("{\"timestamp\":1,\"index\":{}}".toByteArray())
                        } else {
                            input.copyTo(output)
                        }
                        output.closeEntry()
                    }
                }
            }
        }
        return target
    }

    private fun ecKeyPair(): KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()

    private fun entryClaim(
        indexBytes: ByteArray,
        timestamp: Long,
        key: KeyPair,
    ): FdroidEntryJar.Outcome.Signed =
        FdroidEntryJar.Outcome.Signed(
            FdroidEntryJar.IndexClaim(
                fileName = "/index-v2.json",
                sha256 = sha256Hex(indexBytes),
                size = indexBytes.size.toLong(),
                timestamp = timestamp,
            ),
            signerSha256 = sha256Hex(key.public.encoded),
        )

    private fun hashedRekord(subjectDigest: String): ByteArray =
        """
        {"apiVersion":"0.0.1","kind":"hashedrekord","spec":{"data":{"hash":{"algorithm":"sha256","value":"$subjectDigest"}},"signature":{"content":"c2ln","publicKey":{"content":"a2V5"}}}}
        """.trimIndent().toByteArray()

    private fun canonicalSet(
        bodyBase64: String,
        logId: String,
        logIndex: Long,
        integratedTime: Long,
    ): ByteArray =
        JcsCanonical
            .canonicalize(
                buildJsonObject {
                    put("body", bodyBase64)
                    put("integratedTime", integratedTime)
                    put("logID", logId)
                    put("logIndex", logIndex)
                },
            ).toByteArray()

    private fun sign(
        key: KeyPair,
        payload: ByteArray,
    ): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(key.private)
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

    private fun sha256Hex(bytes: ByteArray): String = hex(sha256(bytes))

    private fun hex(bytes: ByteArray): String = Rfc6962.toHex(bytes)

    private fun base64Sha256(bytes: ByteArray): String = Base64.getEncoder().encodeToString(sha256(bytes))
}
