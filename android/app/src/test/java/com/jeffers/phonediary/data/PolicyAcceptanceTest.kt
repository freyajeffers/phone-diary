package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.Ed25519
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    }

    @Test
    fun `a key id this build did not pin is refused even with a valid signature`() {
        // The server minted a key after the APK was signed. Its signature is real; the key
        // is not ours.
        val attacker = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(freshKeyPair().public)))
        val outcome = PolicyAcceptance.apply(delivery(1, "other-key", attacker), store())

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
            delivery(revision = 4, keyId = "pinned-1", keyPair = theirs)
        val outcome = PolicyAcceptance.apply(substituted, store())

        assertEquals(PolicyAcceptance.Outcome.Refused(4, "signature_invalid"), outcome)
        assertEquals(null, store().load())
    }

    @Test
    fun `a policy signed by the pinned key is applied and the pin is what is stored`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))

        val outcome = PolicyAcceptance.apply(delivery(2, "pinned-1", ours), store())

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
        val outcome = PolicyAcceptance.apply(delivery(1, "dev-key", first), store())
        assertEquals(PolicyAcceptance.Outcome.Applied(1), outcome)

        val swapped = PolicyAcceptance.apply(delivery(2, "dev-key", freshKeyPair()), store())
        assertEquals(PolicyAcceptance.Outcome.Refused(2, "signature_invalid"), swapped)
        assertEquals(1, store().load()?.revision)
    }

    @Test
    fun `a changed key id is refused before any signature is checked`() {
        PinnedSigningKeys.install(emptyMap())
        val first = freshKeyPair()
        assertEquals(PolicyAcceptance.Outcome.Applied(1), PolicyAcceptance.apply(delivery(1, "key-a", first), store()))

        val changed = PolicyAcceptance.apply(delivery(2, "key-b", freshKeyPair()), store())
        assertEquals(PolicyAcceptance.Outcome.Refused(2, "key_changed"), changed)
    }

    @Test
    fun `a replay of the revision in force is not an update`() {
        val ours = freshKeyPair()
        PinnedSigningKeys.install(mapOf("pinned-1" to pem(ours.public)))
        assertEquals(PolicyAcceptance.Outcome.Applied(3), PolicyAcceptance.apply(delivery(3, "pinned-1", ours), store()))

        assertEquals(PolicyAcceptance.Outcome.Current, PolicyAcceptance.apply(delivery(3, "pinned-1", ours), store()))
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
