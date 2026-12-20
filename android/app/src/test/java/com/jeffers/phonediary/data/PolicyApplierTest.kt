package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.admin.DeviceOwnerPolicyController
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.PolicyEnvelope
import com.jeffers.phonediary.sync.PolicyApplier
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class PolicyApplierTest {
    @get:Rule
    val storage = StorageRule()

    @Before
    fun resetCustodySeams() {
        SplitCustodyStore.reset()
    }

    @Test
    fun `device owner hardening failure is rejected and not stored`() {
        val api = FakePolicyApi(signedPolicy())
        val outcome =
            PolicyApplier.apply(
                api = api,
                store = PolicyStore(storage.database),
                context = enrolled(),
                hardener = { _, _ -> DeviceOwnerPolicyController.Outcome.Failed("private_dns_apply_failed") },
            )

        // The stable code comes first so the portal can explain it; the platform's
        // own message follows after the colon for the log and the ack row.
        assertEquals(
            PolicyApplier.Outcome.Rejected(7, "hardening_failed: private_dns_apply_failed"),
            outcome,
        )
        assertEquals(listOf(Ack(7, "rejected", "hardening_failed: private_dns_apply_failed")), api.acks)
        assertNull(PolicyStore(storage.database).load())
    }

    @Test
    fun `hardening categories come from the incoming policy body`() {
        val canonical =
            """
            {"rules":{"collection":{"required":["notifications","location_precise"]}}}
            """.trimIndent()

        assertEquals(
            setOf("notifications", "location_precise"),
            PolicyApplier.requiredCategories(canonical),
        )
    }

    @Test
    fun `ordinary non-owner accepts policy without device-owner hardening`() {
        val api = FakePolicyApi(signedPolicy())
        val outcome =
            PolicyApplier.apply(
                api = api,
                store = PolicyStore(storage.database),
                context = enrolled(),
                hardener = { _, _ -> DeviceOwnerPolicyController.Outcome.NotOwner },
            )

        assertEquals(PolicyApplier.Outcome.Applied(7), outcome)
        assertEquals(listOf(Ack(7, "applied", null)), api.acks)
        assertEquals(7, PolicyStore(storage.database).load()?.revision)
    }

    @Test
    fun `valid policy without an owner context is stored and acknowledged`() {
        val api = FakePolicyApi(signedPolicy())
        val outcome = PolicyApplier.apply(api, PolicyStore(storage.database), context = enrolled())

        assertTrue(outcome is PolicyApplier.Outcome.Applied)
        assertEquals(listOf(Ack(7, "applied", null)), api.acks)
        assertEquals(7, PolicyStore(storage.database).load()?.revision)
    }

    /**
     * The enrollment a v2 envelope is bound to.
     *
     * Wave S0-2B retired the version that named no device: the fetch must now carry an
     * envelope this phone can check against its own pairing, so the applier needs one to
     * apply anything at all. No tokens are set, so nothing here reaches the Keystore —
     * the file is written as plain JSON and read back by the same store.
     */
    private fun enrolled(): Context {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DeviceStore(context).save(
            Enrollment(
                deviceId = DEVICE_ID,
                familyId = FAMILY_ID,
                keyFingerprint = "fp-test",
                publicKeyPem = "pem-test",
            ),
        )
        return context
    }

    private fun signedPolicy(): JsonObject {
        val canonical = """{"device_owner":{"hardening_profile":"standard"},"rules":{"apps":[]}}"""
        val keyPair = Ed25519.keyPairGenerator().generateKeyPair()
        // R12-A2-02 requires the test build to carry the signer pin explicitly.
        PinnedSigningKeys.install(mapOf("test-key" to pem(keyPair.public)))
        // The signature covers the tagged v2 envelope, not the body: the envelope is what
        // names this device, this family, revision 7 and the hash of the body above.
        val envelope =
            PolicyEnvelope.Policy(
                deviceId = DEVICE_ID,
                familyId = FAMILY_ID,
                policyVersion = 7,
                bodySha256 = sha256Hex(canonical.toByteArray()),
                issuedAt = "2026-12-13T00:00:00.000Z",
                signingKeyId = "test-key",
            )
        val signed = (PolicyEnvelope.POLICY_DOMAIN + envelope.canonical()).toByteArray()
        val signature = sign(keyPair.private, signed)
        return buildJsonObject {
            put("revision", 7)
            put("canonical", canonical)
            put("sha256", sha256Hex(canonical.toByteArray()))
            put("key_id", "test-key")
            put("signing_key", pem(keyPair.public))
            put("envelope_version", PolicyAcceptance.ENVELOPE_V2)
            put("signed_payload", Base64.getEncoder().encodeToString(signed))
            put(
                "envelope",
                buildJsonObject {
                    put("signature", Base64.getEncoder().encodeToString(signature))
                },
            )
        }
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
        "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(publicKey.encoded) +
            "\n-----END PUBLIC KEY-----"

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private data class Ack(
        val revision: Int,
        val result: String,
        val reason: String?,
    )

    private companion object {
        const val DEVICE_ID = "7f3d0a3c-0000-4000-8000-00000000aa01"
        const val FAMILY_ID = "19a4e2b8-0000-4000-8000-00000000bb02"
    }

    private class FakePolicyApi(
        private val response: JsonObject,
    ) : PolicyApi {
        val acks = mutableListOf<Ack>()

        override fun fetchPolicy(): JsonObject = response

        override fun ackPolicy(
            revision: Int,
            result: String,
            reasonCode: String?,
        ): JsonObject {
            acks += Ack(revision, result, reasonCode)
            return buildJsonObject { }
        }
    }
}
