package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.ParentCosignature
import com.jeffers.phonediary.security.PinnedParentKey
import com.jeffers.phonediary.security.PolicyEnvelope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64

/**
 * W12-02C: a latched household's policy needs both signatures, and a policy cannot latch the
 * phone without the parent's own half or unlatch it once it is latched.
 */
@RunWith(RobolectricTestRunner::class)
class PolicyCosignVerificationTest {
    @get:Rule
    val storage = StorageRule()

    @After
    fun clearCustody() {
        PinnedSigningKeys.install(emptyMap())
        SplitCustodyStore.reset()
        committed = null
    }

    @Before
    fun resetCustodySeams() {
        SplitCustodyStore.reset()
    }

    @Test
    fun `a latched phone refuses a policy with no parent signature and keeps the last good one`() {
        val server = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(server.public)))
        assertEquals(
            PolicyAcceptance.Outcome.Applied(1),
            PolicyAcceptance.apply(delivery(server, 1, BODY_1, null), store(), binding = BINDING),
        )
        latchedTo(listOf(pinned("parent-a")))

        val outcome = PolicyAcceptance.apply(delivery(server, 2, BODY_2, null), store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(2, PolicyAcceptance.PARENT_COSIGNATURE_REFUSED), outcome)
        assertEquals(1, store().load()?.revision)
    }

    @Test
    fun `a latched phone applies a policy co-signed by a pinned parent key`() {
        val server = freshKeyPair()
        val parent = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(server.public)))
        latchedTo(listOf(pinned("parent-a", parent)))

        val signed = parentCosignature("parent-a", parent, BODY_2)
        val outcome = PolicyAcceptance.apply(delivery(server, 1, BODY_2, signed), store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Applied(1), outcome)
        assertEquals(1, store().load()?.revision)
    }

    @Test
    fun `a parent signature that does not verify is the same refusal as a missing one`() {
        val server = freshKeyPair()
        val pinnedParent = freshKeyPair()
        val attacker = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(server.public)))
        latchedTo(listOf(pinned("parent-a", pinnedParent)))

        // Signed by a real key, but not the one pinned under that id.
        val forged = parentCosignature("parent-a", attacker, BODY_1).copy(challengeB64Url = null)
        assertEquals(
            PolicyAcceptance.Outcome.Refused(1, PolicyAcceptance.PARENT_COSIGNATURE_REFUSED),
            PolicyAcceptance.apply(delivery(server, 1, BODY_1, forged), store(), binding = BINDING),
        )
        // Naming a key this phone never pinned is refused the same way.
        val stranger = parentCosignature("parent-z", attacker, BODY_1)
        assertEquals(
            PolicyAcceptance.Outcome.Refused(1, PolicyAcceptance.PARENT_COSIGNATURE_REFUSED),
            PolicyAcceptance.apply(delivery(server, 1, BODY_1, stranger), store(), binding = BINDING),
        )
    }

    @Test
    fun `an unlatched phone latches on a co-signed policy that pins its parent keys`() {
        val server = freshKeyPair()
        val parent = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(server.public)))
        captureCommit()
        val body = policyBody(1, custodyBlock(listOf(pinned("parent-a", parent), pinned("parent-b"))))

        val outcome =
            PolicyAcceptance.apply(
                delivery(server, 1, body, parentCosignature("parent-a", parent, body)),
                store(),
                binding = BINDING,
            )

        assertEquals(PolicyAcceptance.Outcome.Applied(1), outcome)
        val (latch, canonical) = committed ?: error("the policy did not commit a latch")
        assertEquals(listOf("parent-a", "parent-b"), latch.keys.map { it.parentKeyId })
        assertEquals(body, canonical)
    }

    @Test
    fun `a latch whose co-signature is not one of the keys it names is refused`() {
        val server = freshKeyPair()
        val named = freshKeyPair()
        val other = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(server.public)))
        captureCommit()
        val body = policyBody(1, custodyBlock(listOf(pinned("parent-a", named))))

        val outcome =
            PolicyAcceptance.apply(
                delivery(server, 1, body, parentCosignature("parent-z", other, body)),
                store(),
                binding = BINDING,
            )

        assertEquals(PolicyAcceptance.Outcome.Refused(1, PolicyAcceptance.PARENT_COSIGNATURE_REFUSED), outcome)
        assertNull("a refused latch must not have been committed", committed)
    }

    @Test
    fun `a latched phone refuses a policy that switches split custody off, even validly signed`() {
        val server = freshKeyPair()
        val parent = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(server.public)))
        latchedTo(listOf(pinned("parent-a", parent)))
        val body = policyBody(1, unlatchBlock())
        val signed = parentCosignature("parent-a", parent, body)

        assertEquals(
            PolicyAcceptance.Outcome.Refused(1, PolicyAcceptance.CUSTODY_UNLATCH_REFUSED),
            PolicyAcceptance.apply(delivery(server, 1, body, signed), store(), binding = BINDING),
        )
    }

    @Test
    fun `a key rotation is committed only when an existing pinned key signed it`() {
        val server = freshKeyPair()
        val parentA = freshKeyPair()
        val parentC = freshKeyPair()
        val current = listOf(pinned("parent-a", parentA), pinned("parent-b"))
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(server.public)))
        latchedTo(current)
        captureCommit()
        val rotated = listOf(pinned("parent-a", parentA), pinned("parent-c", parentC))
        val body = policyBody(1, custodyBlock(rotated))

        // The new key alone cannot rotate itself in.
        val byNew =
            PolicyAcceptance.apply(
                delivery(server, 1, body, parentCosignature("parent-c", parentC, body)),
                store(),
                binding = BINDING,
            )
        assertEquals(PolicyAcceptance.Outcome.Refused(1, PolicyAcceptance.PARENT_COSIGNATURE_REFUSED), byNew)
        assertNull(committed)

        val byExisting =
            PolicyAcceptance.apply(
                delivery(server, 1, body, parentCosignature("parent-a", parentA, body)),
                store(),
                binding = BINDING,
            )
        assertEquals(PolicyAcceptance.Outcome.Applied(1), byExisting)
        assertEquals(
            setOf("parent-a", "parent-c"),
            committed
                ?.first
                ?.keys
                ?.map { it.parentKeyId }
                ?.toSet(),
        )
    }

    @Test
    fun `a policy refused by hardening does not latch custody or pin keys`() {
        val server = freshKeyPair()
        val parent = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(server.public)))
        captureCommit()
        val body = policyBody(1, custodyBlock(listOf(pinned("parent-a", parent))))

        val outcome =
            PolicyAcceptance.apply(
                delivery(server, 1, body, parentCosignature("parent-a", parent, body)),
                store(),
                harden = { _, _ -> "hardening_refused" },
                binding = BINDING,
            )

        assertEquals(PolicyAcceptance.Outcome.Refused(1, "hardening_failed: hardening_refused"), outcome)
        assertNull("a refused policy must not have latched custody", committed)
        assertNull(store().load())
    }

    private var committed: Pair<PolicyCustody, String>? = null

    private fun captureCommit() {
        CustodyCommit.install { custody, canonical, _ ->
            committed = custody to canonical
            null
        }
    }

    private fun latchedTo(keys: List<PinnedParentKey>) {
        CustodyLatch.install { true }
        PinnedParentKeys.install { keys }
        CustodyCommit.install { _, _, _ -> null }
    }

    private fun store(): PolicyStore = PolicyStore(storage.database)

    private fun pinned(
        id: String,
        pair: KeyPair = freshKeyPair(),
    ): PinnedParentKey = PinnedParentKey(parentKeyId = id, scheme = PinnedParentKey.SCHEME_ED25519, publicKeyPem = pem(pair.public))

    private fun custodyBlock(
        keys: List<PinnedParentKey>,
        latched: Boolean = true,
    ): JsonObject =
        buildJsonObject {
            put("latched", latched)
            put(
                "parent_keys",
                buildJsonArray {
                    keys.forEach { key ->
                        add(
                            buildJsonObject {
                                put("parent_key_id", key.parentKeyId)
                                put("scheme", key.scheme)
                                put("public_key_pem", key.publicKeyPem)
                                if (key.rpId.isNotEmpty()) put("rp_id", key.rpId)
                            },
                        )
                    }
                },
            )
        }

    private fun unlatchBlock(): JsonObject = buildJsonObject { put("latched", false) }

    private fun policyBody(
        revision: Int,
        custody: JsonObject?,
    ): String =
        buildJsonObject {
            put("rules", buildJsonObject { put("apps", buildJsonArray {}) })
            put("revision", revision)
            if (custody != null) put("device_owner", buildJsonObject { put("split_custody", custody) })
        }.toString()

    private fun delivery(
        server: KeyPair,
        revision: Int,
        body: String,
        parentCosignature: ParentCosignature?,
    ): PolicyDelivery {
        val envelope =
            PolicyEnvelope.Policy(
                deviceId = BINDING.deviceId,
                familyId = BINDING.familyId,
                policyVersion = revision,
                bodySha256 = sha256Hex(body.toByteArray()),
                issuedAt = "2026-12-12T00:00:00.000Z",
                signingKeyId = "pinned-1",
            )
        val signed = (PolicyEnvelope.POLICY_DOMAIN + envelope.canonical()).toByteArray()
        return PolicyDelivery(
            revision = revision,
            canonical = body,
            sha256 = sha256Hex(body.toByteArray()),
            keyId = "pinned-1",
            signingKeyPem = pem(server.public),
            signature = Base64.getEncoder().encodeToString(sign(server, signed)),
            envelopeVersion = PolicyAcceptance.ENVELOPE_V2,
            signedPayloadBase64 = Base64.getEncoder().encodeToString(signed),
            parentCosignature = parentCosignature,
        )
    }

    private fun parentCosignature(
        keyId: String,
        parent: KeyPair,
        canonical: String,
    ): ParentCosignature {
        val bytes = canonical.toByteArray()
        return ParentCosignature(
            parentKeyId = keyId,
            scheme = PinnedParentKey.SCHEME_ED25519,
            signatureB64 = Base64.getEncoder().encodeToString(sign(parent, bytes)),
            challengeB64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(bytes)),
        )
    }

    private fun freshKeyPair(): KeyPair = Ed25519.keyPairGenerator().generateKeyPair()

    private fun sign(
        keyPair: KeyPair,
        message: ByteArray,
    ): ByteArray =
        Ed25519.signature().run {
            initSign(keyPair.private)
            update(message)
            sign()
        }

    private fun pem(publicKey: PublicKey): String =
        "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(publicKey.encoded) +
            "\n-----END PUBLIC KEY-----"

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun sha256Hex(bytes: ByteArray): String = sha256(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        val BINDING = PolicyBinding(deviceId = "7f3d0a3c-0000-4000-8000-00000000aa01", familyId = "19a4e2b8-0000-4000-8000-00000000bb02")
        const val BODY_1 = """{"rules":{"apps":[]},"revision":1}"""
        const val BODY_2 = """{"rules":{"apps":[]},"revision":2}"""
    }
}
