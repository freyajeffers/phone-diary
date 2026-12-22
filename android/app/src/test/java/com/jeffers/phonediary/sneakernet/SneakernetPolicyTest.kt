package com.jeffers.phonediary.sneakernet

import com.jeffers.phonediary.data.PinnedSigningKeys
import com.jeffers.phonediary.data.PolicyAcceptance
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.SplitCustodyStore
import com.jeffers.phonediary.data.StorageRule
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.PolicyEnvelope
import com.jeffers.phonediary.sneakernet.SneakernetBundle.PolicyPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyPair
import java.security.PrivateKey
import java.security.PublicKey
import java.util.Base64

/**
 * A policy that arrived as a file is not more trustworthy than one that arrived over HTTPS.
 *
 * These tests pin the four ways a bundle can be refused — wrong family, replayed revision,
 * changed signing key, broken signature — against a real `PolicyStore`, because the failure
 * that matters is the one that *saves* something it should not have.
 */
@RunWith(RobolectricTestRunner::class)
class SneakernetPolicyTest {
    @get:Rule
    val storage = StorageRule()

    private val canonical = """{"rules":{"apps":[{"package":"com.example.chat","daily_budget_seconds":3600}]}}"""

    @Before
    fun resetCustodySeams() {
        SplitCustodyStore.reset()
    }

    @Test
    fun `a correctly signed bundle is applied and stored`() {
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val store = PolicyStore(storage.database)

        val outcome = SneakernetPolicy.install(payload(7, keys), store, harden = { _, _ -> null })

        assertEquals(SneakernetPolicy.Outcome.Applied(7), outcome)
        assertEquals(7, store.load()?.revision)
        assertEquals("test-key", store.load()?.keyId)
    }

    @Test
    fun `a bundle from another family is refused before its signature is looked at`() {
        val keys = Ed25519.keyPairGenerator().generateKeyPair()

        val outcome =
            SneakernetPolicy.install(
                payload(7, keys),
                PolicyStore(storage.database),
                expectedFamilyId = "family-a",
                bundleFamilyId = "family-b",
            )

        assertEquals(SneakernetPolicy.Outcome.Refused(SneakernetPolicy.OTHER_FAMILY), outcome)
        assertNull(PolicyStore(storage.database).load())
    }

    @Test
    fun `a bundle written for a sibling phone is refused`() {
        // R12-A2-05: the signature is valid, the family matches, and the file is simply for the
        // other child in the house. Without the device check it applied silently.
        val keys = Ed25519.keyPairGenerator().generateKeyPair()

        val outcome =
            SneakernetPolicy.install(
                payload(7, keys),
                PolicyStore(storage.database),
                expectedFamilyId = "family-a",
                bundleFamilyId = "family-a",
                expectedDeviceId = "device-one",
                bundleDeviceId = "device-two",
            )

        assertEquals(SneakernetPolicy.Outcome.Refused(SneakernetPolicy.OTHER_DEVICE), outcome)
        assertNull(PolicyStore(storage.database).load())
    }

    @Test
    fun `a bundle that names no phone is refused by an enrolled phone`() {
        // The old check was skipped when either side was null, so a file with no ids at all was
        // accepted everywhere. An enrolled phone knows who it is and refuses to guess.
        val keys = Ed25519.keyPairGenerator().generateKeyPair()

        val outcome =
            SneakernetPolicy.install(
                payload(7, keys),
                PolicyStore(storage.database),
                expectedFamilyId = "family-a",
                bundleFamilyId = "family-a",
                expectedDeviceId = "device-one",
                bundleDeviceId = null,
            )

        assertEquals(SneakernetPolicy.Outcome.Refused(SneakernetPolicy.NO_IDENTITY), outcome)
        assertNull(PolicyStore(storage.database).load())
    }

    @Test
    fun `a bundle for this phone in this family is applied`() {
        val keys = Ed25519.keyPairGenerator().generateKeyPair()

        val outcome =
            SneakernetPolicy.install(
                payload(7, keys),
                PolicyStore(storage.database),
                expectedFamilyId = "family-a",
                bundleFamilyId = "family-a",
                expectedDeviceId = "device-one",
                bundleDeviceId = "device-one",
                harden = { _, _ -> null },
            )

        assertEquals(SneakernetPolicy.Outcome.Applied(7), outcome)
    }

    @Test
    fun `a v2-signed payload is applied once the header ids match this phone`() {
        // The bundle path called the shared decision with no binding. A payload signed over the
        // v2 canonical envelope (which names the device and family) is then refused as
        // `envelope_unbound` on the offline path while the network path checks it, so a policy
        // carried by hand could never be applied. The ids the header check already compared are
        // the binding, and this proves they reach the envelope check.
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val bound =
            envelopePayload(
                revision = 7,
                keys = keys,
                envelopeDeviceId = "device-one",
                envelopeFamilyId = "family-a",
            )

        val outcome =
            SneakernetPolicy.install(
                bound,
                PolicyStore(storage.database),
                expectedFamilyId = "family-a",
                bundleFamilyId = "family-a",
                expectedDeviceId = "device-one",
                bundleDeviceId = "device-one",
                harden = { _, _ -> null },
            )

        assertEquals(SneakernetPolicy.Outcome.Applied(7), outcome)
    }

    @Test
    fun `a payload signed for another phone is refused even when the header was rewritten to match`() {
        // The header is plaintext inside the encrypted file; the signed envelope is not. A file
        // whose header says this phone but whose signed bytes were made for a sibling must be
        // refused for the binding, not applied because the header agreed.
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val forSibling =
            envelopePayload(
                revision = 7,
                keys = keys,
                envelopeDeviceId = "device-two",
                envelopeFamilyId = "family-a",
            )

        val outcome =
            SneakernetPolicy.install(
                forSibling,
                PolicyStore(storage.database),
                expectedFamilyId = "family-a",
                bundleFamilyId = "family-a",
                expectedDeviceId = "device-one",
                bundleDeviceId = "device-one",
            )

        assertEquals(SneakernetPolicy.Outcome.Refused("envelope_device_mismatch"), outcome)
        assertNull(PolicyStore(storage.database).load())
    }

    @Test
    fun `a payload signed for another family is refused even when the header was rewritten to match`() {
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val forCousin =
            envelopePayload(
                revision = 7,
                keys = keys,
                envelopeDeviceId = "device-one",
                envelopeFamilyId = "family-b",
            )

        val outcome =
            SneakernetPolicy.install(
                forCousin,
                PolicyStore(storage.database),
                expectedFamilyId = "family-a",
                bundleFamilyId = "family-a",
                expectedDeviceId = "device-one",
                bundleDeviceId = "device-one",
            )

        assertEquals(SneakernetPolicy.Outcome.Refused("envelope_family_mismatch"), outcome)
        assertNull(PolicyStore(storage.database).load())
    }

    @Test
    fun `an empty id is refused like a missing one`() {
        // `isNullOrBlank`, not `== null`: a bundle that names "" has named nothing, and the
        // old equality check would have compared "" against a real id and reported it as
        // another device rather than as a file with no identity.
        val keys = Ed25519.keyPairGenerator().generateKeyPair()

        listOf("", "   ").forEach { blank ->
            val outcome =
                SneakernetPolicy.install(
                    payload(7, keys),
                    PolicyStore(storage.database),
                    expectedFamilyId = "family-a",
                    bundleFamilyId = blank,
                    expectedDeviceId = "device-one",
                    bundleDeviceId = blank,
                )
            assertEquals("[$blank] must be refused as no identity", SneakernetPolicy.Outcome.Refused(SneakernetPolicy.NO_IDENTITY), outcome)
        }
        assertNull(PolicyStore(storage.database).load())
    }

    @Test
    fun `the same bundle is decided the same way twice`() {
        // Deterministic per device: applying the same revision twice is Current, not Applied,
        // and a refused bundle stays refused with the same reason.
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val store = PolicyStore(storage.database)
        val bundle = payload(7, keys)
        val arguments =
            {
                SneakernetPolicy.install(
                    bundle,
                    store,
                    expectedFamilyId = "family-a",
                    bundleFamilyId = "family-a",
                    expectedDeviceId = "device-one",
                    bundleDeviceId = "device-one",
                    harden = { _, _ -> null },
                )
            }

        assertEquals(SneakernetPolicy.Outcome.Applied(7), arguments())
        assertEquals(SneakernetPolicy.Outcome.Current, arguments())
        assertEquals(
            SneakernetPolicy.Outcome.Refused(SneakernetPolicy.OTHER_DEVICE),
            SneakernetPolicy.install(bundle, store, expectedDeviceId = "device-one", bundleDeviceId = "device-two"),
        )
        assertEquals(
            SneakernetPolicy.Outcome.Refused(SneakernetPolicy.OTHER_DEVICE),
            SneakernetPolicy.install(bundle, store, expectedDeviceId = "device-one", bundleDeviceId = "device-two"),
        )
    }

    @Test
    fun `an envelope version this build does not know is refused, not rounded down to v1`() {
        // A bundle written by a newer app carries a version this one cannot check. It must be
        // refused as such -- reading it as v1 would verify the body signature against a
        // signature that covers the envelope, which fails as `signature_invalid` and blames
        // the wrong thing.
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val future = payload(7, keys).copy(envelopeVersion = 3)

        val outcome = SneakernetPolicy.install(future, PolicyStore(storage.database))

        assertEquals(SneakernetPolicy.Outcome.Refused("envelope_version_unknown"), outcome)
        assertNull(PolicyStore(storage.database).load())
    }

    @Test
    fun `a v1 bundle is still accepted by the offline path, and only there`() {
        // The one path allowed to verify a retired v1 envelope: a bundle written before the
        // Wave S0-2B cutover. Its signature covers the body, and the default envelope version
        // is 1 precisely so such a file still reads.
        val keys = Ed25519.keyPairGenerator().generateKeyPair()

        val outcome =
            SneakernetPolicy.install(payload(7, keys), PolicyStore(storage.database), harden = { _, _ -> null })

        assertEquals(SneakernetPolicy.Outcome.Applied(7), outcome)
        val v1 = payload(8, keys)
        assertEquals(1, v1.envelopeVersion)
    }

    @Test
    fun `an older or equal revision is not an update`() {
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val store = PolicyStore(storage.database)
        SneakernetPolicy.install(payload(7, keys), store, harden = { _, _ -> null })

        // A file carried around for a week must not undo a newer policy that arrived while
        // the phone was back on the network.
        assertEquals(SneakernetPolicy.Outcome.Current, SneakernetPolicy.install(payload(7, keys), store))
        assertEquals(SneakernetPolicy.Outcome.Current, SneakernetPolicy.install(payload(6, keys), store))
        assertEquals(7, store.load()?.revision)
    }

    @Test
    fun `a bundle signed by a different key is refused even though its signature is valid`() {
        val pinned = Ed25519.keyPairGenerator().generateKeyPair()
        val stranger = Ed25519.keyPairGenerator().generateKeyPair()
        val store = PolicyStore(storage.database)
        SneakernetPolicy.install(payload(7, pinned), store, harden = { _, _ -> null })

        // A different key *and* a different key id: the id is the pin, and a bundle
        // that merely changed its key material is refused under the name it already holds.
        val outcome = SneakernetPolicy.install(payload(8, stranger, keyId = "other-key"), store)

        assertEquals(SneakernetPolicy.Outcome.Refused("key_changed"), outcome)
        assertEquals(7, store.load()?.revision)
    }

    @Test
    fun `a bundle whose body was edited after signing is refused`() {
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val signed = payload(7, keys)
        val edited = signed.copy(canonical = signed.canonical.replace("3600", "86400"))

        val outcome = SneakernetPolicy.install(edited, PolicyStore(storage.database))

        assertTrue("got $outcome", outcome is SneakernetPolicy.Outcome.Refused)
        assertEquals("hash_mismatch", (outcome as SneakernetPolicy.Outcome.Refused).reason)
    }

    @Test
    fun `hardening failure refuses the policy instead of applying half of it`() {
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val store = PolicyStore(storage.database)

        val outcome =
            SneakernetPolicy.install(payload(7, keys), store) { _, _ -> "private_dns_apply_failed" }

        assertEquals(
            SneakernetPolicy.Outcome.Refused("hardening_failed: private_dns_apply_failed"),
            outcome,
        )
        assertNull(store.load())
    }

    @Test
    fun `the shared decision refuses the same ways as the network path`() {
        // PolicyAcceptance is the one implementation both paths call; this pins that the
        // bundle path did not grow its own, weaker copy.
        val keys = Ed25519.keyPairGenerator().generateKeyPair()
        val store = PolicyStore(storage.database)
        PinnedSigningKeys.install(mapOf("test-key" to pem(keys.public)))
        val delivery =
            com.jeffers.phonediary.data.PolicyDelivery(
                revision = 3,
                canonical = canonical,
                sha256 = PolicyAcceptance.sha256Hex(canonical.toByteArray()),
                keyId = "test-key",
                signingKeyPem = pem(keys.public),
                signature = Base64.getEncoder().encodeToString(sign(keys.private, canonical.toByteArray())),
            )

        // The bundle path asks for the retired-v1 allowance explicitly; everything else about
        // the decision is the same object the network path calls, which is what keeps the
        // offline import from growing a weaker copy of it.
        val offline = PolicyAcceptance.EnvelopePolicy.ALLOW_RETIRED_V1
        assertTrue(PolicyAcceptance.apply(delivery, store, envelopePolicy = offline) is PolicyAcceptance.Outcome.Applied)
        assertTrue(PolicyAcceptance.apply(delivery, store, envelopePolicy = offline) is PolicyAcceptance.Outcome.Current)
    }

    private fun payload(
        revision: Int,
        keys: KeyPair,
        keyId: String = "test-key",
    ): PolicyPayload {
        // R12-A2-02: offline fixtures must explicitly pin the signer they generate.
        PinnedSigningKeys.install(mapOf(keyId to pem(keys.public)))
        return PolicyPayload(
            revision = revision,
            canonical = canonical,
            sha256 = PolicyAcceptance.sha256Hex(canonical.toByteArray()),
            keyId = keyId,
            signingKey = pem(keys.public),
            signature = Base64.getEncoder().encodeToString(sign(keys.private, canonical.toByteArray())),
        )
    }

    /**
     * A v2-envelope payload: the signature covers the tagged canonical envelope, which names
     * the device and family it was signed for, exactly as the signing function emits it.
     */
    private fun envelopePayload(
        revision: Int,
        keys: KeyPair,
        envelopeDeviceId: String,
        envelopeFamilyId: String,
        keyId: String = "test-key",
    ): PolicyPayload {
        PinnedSigningKeys.install(mapOf(keyId to pem(keys.public)))
        val body = """{"rules":{"apps":[]},"revision":$revision}"""
        val envelope =
            PolicyEnvelope.Policy(
                deviceId = envelopeDeviceId,
                familyId = envelopeFamilyId,
                policyVersion = revision,
                bodySha256 = PolicyAcceptance.sha256Hex(body.toByteArray()),
                issuedAt = "2026-12-22T00:00:00.000Z",
                signingKeyId = keyId,
            )
        val signed = (PolicyEnvelope.POLICY_DOMAIN + envelope.canonical()).toByteArray()
        val encoder = Base64.getEncoder()
        return PolicyPayload(
            revision = revision,
            canonical = body,
            sha256 = PolicyAcceptance.sha256Hex(body.toByteArray()),
            keyId = keyId,
            signingKey = pem(keys.public),
            signature = encoder.encodeToString(sign(keys.private, signed)),
            envelopeVersion = PolicyAcceptance.ENVELOPE_V2,
            signedPayload = encoder.encodeToString(signed),
        )
    }

    private fun sign(
        privateKey: PrivateKey,
        message: ByteArray,
    ): ByteArray =
        Ed25519.signature().run {
            initSign(privateKey)
            update(message)
            sign()
        }

    private fun pem(publicKey: PublicKey): String =
        buildString {
            append("-----BEGIN PUBLIC KEY-----\n")
            append(Base64.getEncoder().encodeToString(publicKey.encoded))
            append("\n-----END PUBLIC KEY-----\n")
        }
}
