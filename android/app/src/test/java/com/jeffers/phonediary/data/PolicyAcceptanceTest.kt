package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.ParentCosignature
import com.jeffers.phonediary.security.PinnedParentKey
import com.jeffers.phonediary.security.PolicyEnvelope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
 * R12-A2-02: the key a policy is verified with is the pin, never the delivery.
 *
 * The old rule compared key *ids* and then verified with the PEM that travelled beside the
 * policy. A server that kept `key_id` and swapped the key material therefore had its own
 * policy accepted, and the same hole existed over the sneakernet bundle because both paths
 * share [PolicyAcceptance]. A compile-time pin is the only version of this a compromised
 * server cannot talk its way out of: the key is in the APK.
 *
 * Ordering matters and is stated in the code: the pin is exclusive when this build carries
 * one, the key this phone already accepted is used when it does not, and the delivery's own
 * PEM is believed only for the very first policy on a build with no pin — trust-on-first-use,
 * which is what a developer build has and what [PinnedSigningKeys.pinned] reports.
 */
@RunWith(RobolectricTestRunner::class)
class PolicyAcceptanceTest {
    @get:Rule
    val storage = StorageRule()

    @After
    fun clearPins() {
        PinnedSigningKeys.install(emptyMap())
        SplitCustodyStore.reset()
    }

    @Before
    fun resetCustodySeams() {
        SplitCustodyStore.reset()
    }

    @Test
    fun `a key id this build did not pin is refused even with a valid signature`() {
        // The server minted a key after the APK was signed. Its signature is real; the key
        // is not ours.
        val attacker = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(freshKeyPair().public)))
        val outcome =
            PolicyAcceptance.apply(v2Delivery(1, "other-key", attacker), store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(1, PolicyAcceptance.KEY_NOT_PINNED), outcome)
        assertEquals(null, store().load())
    }

    @Test
    fun `a pinned key id travels with a swapped key and the substitution is refused`() {
        // The attack the P0 was about: same id, new key material, signature valid for the
        // new key. The pin's PEM is used, so the signature does not verify.
        val ours = freshKeyPair()
        val theirs = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val substituted =
            v2Delivery(revision = 4, keyId = "pinned-1", keyPair = theirs)
        val outcome = PolicyAcceptance.apply(substituted, store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(4, "signature_invalid"), outcome)
        assertEquals(null, store().load())
    }

    @Test
    fun `a policy signed by the pinned key is applied and the pin is what is stored`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val outcome = PolicyAcceptance.apply(v2Delivery(2, "pinned-1", ours), store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Applied(2), outcome)
        val stored = store().load()
        assertEquals(2, stored?.revision)
        assertEquals(pem(ours.public), stored?.signingKeyPem)
    }

    @Test
    fun `without a pin the first policy is trusted and a later swap is not`() {
        // A developer build: no pin, so trust-on-first-use. The phone then holds the key it
        // accepted under that id and a second delivery cannot re-key it.
        val first = freshKeyPair()
        val outcome = PolicyAcceptance.apply(v2Delivery(1, "dev-key", first), store(), binding = BINDING)
        assertEquals(PolicyAcceptance.Outcome.Applied(1), outcome)

        val swapped =
            PolicyAcceptance.apply(v2Delivery(2, "dev-key", freshKeyPair()), store(), binding = BINDING)
        assertEquals(PolicyAcceptance.Outcome.Refused(2, "signature_invalid"), swapped)
        assertEquals(1, store().load()?.revision)
    }

    @Test
    fun `a changed key id is refused before any signature is checked`() {
        PinnedSigningKeys.install(emptyMap())
        val first = freshKeyPair()
        assertEquals(
            PolicyAcceptance.Outcome.Applied(1),
            PolicyAcceptance.apply(v2Delivery(1, "key-a", first), store(), binding = BINDING),
        )

        val changed =
            PolicyAcceptance.apply(v2Delivery(2, "key-b", freshKeyPair()), store(), binding = BINDING)
        assertEquals(PolicyAcceptance.Outcome.Refused(2, "key_changed"), changed)
    }

    @Test
    fun `a replay of the revision in force is not an update`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))
        assertEquals(
            PolicyAcceptance.Outcome.Applied(3),
            PolicyAcceptance.apply(v2Delivery(3, "pinned-1", ours), store(), binding = BINDING),
        )

        assertEquals(
            PolicyAcceptance.Outcome.Current,
            PolicyAcceptance.apply(v2Delivery(3, "pinned-1", ours), store(), binding = BINDING),
        )
    }

    @Test
    fun `the compiled pin is read out of its build string`() {
        val ours = freshKeyPair()
        val encoded =
            "pinned-1:" +
                Base64.getEncoder().encodeToString(pem(ours.public).toByteArray()) +
                ",broken-not-base64,another:bm90IGEga2V5"
        val parsed = PinnedSigningKeys.parse(encoded)

        // The readable pair survives, an entry that does not decode is dropped rather than
        // kept half-read, and a payload that is not a PEM is refused.
        assertEquals(setOf("pinned-1"), parsed.keys)
        assertTrue(parsed.containsKey("pinned-1"))
        assertEquals(emptyMap<String, String>(), PinnedSigningKeys.parse(""))
    }

    // ---------------------------------------------------------------------------------
    // R10-05: the client half of dual-accept.
    //
    // A v1 signature covers the policy body and nothing else, so it proves "some key signed
    // these rules" and not "these rules are for this phone, at this revision, in this family".
    // v2 covers a tag and an envelope that names all five, and the device checks each one
    // against what it already holds. The tests below are one binding each, because the failure
    // the audit described is exactly the one where four of them hold and the fifth does not.
    // ---------------------------------------------------------------------------------

    @Test
    fun `a v2 envelope bound to this phone, family and revision is applied`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val outcome = PolicyAcceptance.apply(v2Delivery(2, "pinned-1", ours), store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Applied(2), outcome)
        assertEquals(2, store().load()?.revision)
    }

    @Test
    fun `a v2 envelope for another device is refused`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val outcome = PolicyAcceptance.apply(v2Delivery(2, "pinned-1", ours, deviceId = "dev-other"), store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(2, "envelope_device_mismatch"), outcome)
        assertEquals(null, store().load())
    }

    @Test
    fun `a v2 envelope for another family is refused`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val outcome = PolicyAcceptance.apply(v2Delivery(2, "pinned-1", ours, familyId = "fam-other"), store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(2, "envelope_family_mismatch"), outcome)
    }

    @Test
    fun `a v2 envelope replayed at another revision is refused`() {
        // The v1 hole: the revision lived outside the signed bytes, so a policy for revision 5
        // could be delivered as revision 6 and applied as an update it never was.
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))
        val delivery = v2Delivery(6, "pinned-1", ours, envelopeRevision = 5)

        val outcome = PolicyAcceptance.apply(delivery, store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(6, "envelope_revision_mismatch"), outcome)
    }

    @Test
    fun `a v2 envelope whose body hash is not the body's is refused`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))
        val delivery = v2Delivery(2, "pinned-1", ours)
        val swapped = delivery.copy(canonical = """{"rules":{"apps":[]},"revision":2,"extra":true}""")

        val outcome = PolicyAcceptance.apply(swapped, store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(2, "hash_mismatch"), outcome)
        assertEquals(null, store().load())
    }

    @Test
    fun `a v2 envelope carrying a field this build does not know is refused`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))
        val envelope =
            PolicyEnvelope.Policy(
                deviceId = BINDING.deviceId,
                familyId = BINDING.familyId,
                policyVersion = 2,
                bodySha256 = sha256Hex(BODY.toByteArray()),
                issuedAt = "2026-12-11T00:00:00.000Z",
                signingKeyId = "pinned-1",
            )
        val canonical = envelope.canonical()
        val tampered = canonical.replaceFirst("{", """{"backdoor":true,""")
        val delivery = v2Delivery(2, "pinned-1", ours, canonicalEnvelope = tampered)

        val outcome = PolicyAcceptance.apply(delivery, store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(2, "envelope_unknown_or_missing_fields"), outcome)
    }

    @Test
    fun `a v2 envelope signed by a key that is not the pin is refused`() {
        val ours = freshKeyPair()
        val theirs = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val outcome = PolicyAcceptance.apply(v2Delivery(2, "pinned-1", theirs), store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(2, "signature_invalid"), outcome)
    }

    @Test
    fun `a v2 envelope under a key id this build did not pin is refused`() {
        // R9-CR-02, in the v2 path: a tagged envelope is not a licence to trust a key. The
        // pin is checked before any envelope field is read, so the refusal names the pin.
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(freshKeyPair().public)))

        val outcome = PolicyAcceptance.apply(v2Delivery(2, "server-injected", freshKeyPair()), store(), binding = BINDING)

        assertEquals(PolicyAcceptance.Outcome.Refused(2, PolicyAcceptance.KEY_NOT_PINNED), outcome)
    }

    @Test
    fun `a v2 envelope with no local identity to bind to is refused`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val outcome = PolicyAcceptance.apply(v2Delivery(2, "pinned-1", ours), store(), binding = null)

        assertEquals(PolicyAcceptance.Outcome.Refused(2, "envelope_unbound"), outcome)
    }

    @Test
    fun `a v1 policy is refused by the network path after the cutover`() {
        // Wave S0-2B: the signing function emits v2 only, so a v1 row is a deployment
        // mismatch, not an older policy. Applying it would look like success while the
        // child's limits never moved.
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val outcome = PolicyAcceptance.apply(delivery(2, "pinned-1", ours), store())

        assertEquals(PolicyAcceptance.Outcome.Refused(2, PolicyAcceptance.ENVELOPE_V1_RETIRED), outcome)
        assertEquals(null, store().load())
    }

    @Test
    fun `the offline bundle path still verifies a v1 policy`() {
        // A bundle written before the cutover is checked against the same pinned key, body hash
        // and revision ordering as a network policy, so it stays verifiable on the one path that
        // can still legitimately carry one.
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val outcome =
            PolicyAcceptance.apply(
                delivery(2, "pinned-1", ours),
                store(),
                envelopePolicy = PolicyAcceptance.EnvelopePolicy.ALLOW_RETIRED_V1,
            )

        assertEquals(PolicyAcceptance.Outcome.Applied(2), outcome)
    }

    @Test
    fun `a latched family refuses a v1 bundle too`() {
        // After the latch the family's guarantee is that a server compromise cannot change the
        // rules. A v1 signature cannot say who issued it, so accepting one would undo the latch
        // from the one direction it exists to protect — including down the offline path.
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))
        CustodyLatch.install { true }

        val outcome =
            PolicyAcceptance.apply(
                delivery(2, "pinned-1", ours),
                store(),
                envelopePolicy = PolicyAcceptance.EnvelopePolicy.ALLOW_RETIRED_V1,
            )

        assertEquals(PolicyAcceptance.Outcome.Refused(2, PolicyAcceptance.ENVELOPE_V1_RETIRED), outcome)
        assertEquals(null, store().load())
    }

    @Test
    fun `a latched phone still accepts a v2 envelope with the other parent's signature`() {
        // W12-02C: after the latch one signature is not enough. The same delivery verifies when
        // the parent's half is present and is refused when it is not.
        val ours = freshKeyPair()
        val parent = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))
        CustodyLatch.install { true }
        PinnedParentKeys.install {
            listOf(
                PinnedParentKey(
                    parentKeyId = "parent-1",
                    scheme = PinnedParentKey.SCHEME_ED25519,
                    publicKeyPem = pem(parent.public),
                ),
            )
        }

        val delivery = v2Delivery(2, "pinned-1", ours)
        val coSigned = delivery.copy(parentCosignature = parentCosignature(parent, delivery.canonical))

        assertEquals(
            PolicyAcceptance.Outcome.Refused(2, PolicyAcceptance.PARENT_COSIGNATURE_REFUSED),
            PolicyAcceptance.apply(delivery, store(), binding = BINDING),
        )
        assertEquals(
            PolicyAcceptance.Outcome.Applied(2),
            PolicyAcceptance.apply(coSigned, store(), binding = BINDING),
        )
    }

    @Test
    fun `rejects release_gate carried by a policy that failed 2-of-2 parent cosignature verification`() {
        // RG-11 (KB-W12-02D). A `release_gate` is only worth anything if it arrives inside a
        // policy the phone actually accepted with both signatures. A compromised server can sign
        // a trojan pin with K_server alone; the latched phone must refuse the whole delivery and
        // keep the last good revision, so the updater never sees the forged pin at all.
        val ours = freshKeyPair()
        val parent = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))
        CustodyLatch.install { true }
        PinnedParentKeys.install {
            listOf(
                PinnedParentKey(
                    parentKeyId = "parent-1",
                    scheme = PinnedParentKey.SCHEME_ED25519,
                    publicKeyPem = pem(parent.public),
                ),
            )
        }
        val forgedBody =
            """{"rules":{"apps":[]},"revision":2,"device_owner":{"auto_update":""" +
                """{"release_gate":{"mode":"parent_pinned",""" +
                """"allowed_apk_sha256":"${"ef".repeat(32)}",""" +
                """"allowed_version_code":2026120801,""" +
                """"allowed_signer_sha256":"${"00".repeat(32)}",""" +
                """"expires_at":"2026-12-21T16:00:00Z"}}}}"""
        val forged = v2Delivery(2, "pinned-1", ours, canonicalBody = forgedBody)

        val outcome = PolicyAcceptance.apply(forged, store(), binding = BINDING)

        assertEquals(
            PolicyAcceptance.Outcome.Refused(2, PolicyAcceptance.PARENT_COSIGNATURE_REFUSED),
            outcome,
        )
        assertEquals(null, store().load())
    }

    @Test
    fun `an envelope version this build does not know is refused`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))
        val delivery = delivery(2, "pinned-1", ours).copy(envelopeVersion = 3)

        assertEquals(
            PolicyAcceptance.Outcome.Refused(2, "envelope_version_unknown"),
            PolicyAcceptance.apply(delivery, store()),
        )
    }

    private fun v2Delivery(
        revision: Int,
        keyId: String,
        keyPair: KeyPair,
        deviceId: String = BINDING.deviceId,
        familyId: String = BINDING.familyId,
        envelopeRevision: Int = revision,
        canonicalEnvelope: String? = null,
        canonicalBody: String? = null,
    ): PolicyDelivery {
        val body = canonicalBody ?: BODY.replace("REVISION", revision.toString())
        val built =
            PolicyEnvelope.Policy(
                deviceId = deviceId,
                familyId = familyId,
                policyVersion = envelopeRevision,
                bodySha256 = sha256Hex(body.toByteArray()),
                issuedAt = "2026-12-11T00:00:00.000Z",
                signingKeyId = keyId,
            )
        val envelope = canonicalEnvelope ?: built.canonical()
        val signed = (PolicyEnvelope.POLICY_DOMAIN + envelope).toByteArray()
        val encoder = Base64.getEncoder()
        return PolicyDelivery(
            revision = revision,
            canonical = body,
            // The fetch reports the *body* hash in both versions; the signature covers the
            // tagged envelope, which is why the two are checked separately.
            sha256 = sha256Hex(body.toByteArray()),
            keyId = keyId,
            signingKeyPem = pem(keyPair.public),
            signature = encoder.encodeToString(sign(keyPair, signed)),
            envelopeVersion = PolicyAcceptance.ENVELOPE_V2,
            signedPayloadBase64 = encoder.encodeToString(signed),
        )
    }

    private companion object {
        val BINDING = PolicyBinding(deviceId = "7f3d0a3c-0000-4000-8000-00000000aa01", familyId = "19a4e2b8-0000-4000-8000-00000000bb02")
        const val BODY = """{"rules":{"apps":[]},"revision":REVISION}"""
    }

    private fun store(): PolicyStore = PolicyStore(storage.database)

    private fun delivery(
        revision: Int,
        keyId: String,
        keyPair: KeyPair,
    ): PolicyDelivery {
        val canonical = """{"rules":{"apps":[]},"revision":$revision}"""
        val bytes = canonical.toByteArray()
        val signature = sign(keyPair, bytes)
        return PolicyDelivery(
            revision = revision,
            canonical = canonical,
            sha256 = sha256Hex(bytes),
            keyId = keyId,
            signingKeyPem = pem(keyPair.public),
            signature = Base64.getEncoder().encodeToString(signature),
        )
    }

    private fun freshKeyPair(): KeyPair = Ed25519.keyPairGenerator().generateKeyPair()

    private fun parentCosignature(
        parent: KeyPair,
        canonical: String,
    ): ParentCosignature {
        val bytes = canonical.toByteArray()
        return ParentCosignature(
            parentKeyId = "parent-1",
            scheme = PinnedParentKey.SCHEME_ED25519,
            signatureB64 = Base64.getEncoder().encodeToString(sign(parent, bytes)),
            challengeB64Url =
                Base64
                    .getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)),
        )
    }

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

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
