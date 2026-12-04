package com.jeffers.phonediary.data

import com.jeffers.phonediary.admin.DeviceOwnerPolicyController
import com.jeffers.phonediary.security.Ed25519
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.util.Base64

class PolicyApplierTest {
    @Test
    fun `device owner hardening failure is rejected and not stored`() {
        val file = Files.createTempFile("policy-applier", ".json").toFile()
        try {
            val api = FakePolicyApi(signedPolicy())
            val outcome =
                PolicyApplier.apply(
                    api = api,
                    store = PolicyStore(file),
                    hardener = { _, _ -> DeviceOwnerPolicyController.Outcome.Failed("private_dns_apply_failed") },
                )

            assertEquals(PolicyApplier.Outcome.Rejected(7, "private_dns_apply_failed"), outcome)
            assertEquals(listOf(Ack(7, "rejected", "private_dns_apply_failed")), api.acks)
            assertNull(PolicyStore(file).load())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `phase one gate failure is rejected and remains retryable`() {
        val file = Files.createTempFile("policy-applier", ".json").toFile()
        try {
            val api = FakePolicyApi(signedPolicy())
            val outcome =
                PolicyApplier.apply(
                    api = api,
                    store = PolicyStore(file),
                    hardener = { _, _ -> DeviceOwnerPolicyController.Outcome.Phase1GateClosed },
                )

            assertEquals(PolicyApplier.Outcome.Rejected(7, "phase1_gate_closed"), outcome)
            assertNull(PolicyStore(file).load())
        } finally {
            file.delete()
        }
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
        val file = Files.createTempFile("policy-applier", ".json").toFile()
        try {
            val api = FakePolicyApi(signedPolicy())
            val outcome =
                PolicyApplier.apply(
                    api = api,
                    store = PolicyStore(file),
                    hardener = { _, _ -> DeviceOwnerPolicyController.Outcome.NotOwner },
                )

            assertEquals(PolicyApplier.Outcome.Applied(7), outcome)
            assertEquals(listOf(Ack(7, "applied", null)), api.acks)
            assertEquals(7, PolicyStore(file).load()?.revision)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `valid policy without an owner context is stored and acknowledged`() {
        val file = Files.createTempFile("policy-applier", ".json").toFile()
        try {
            val api = FakePolicyApi(signedPolicy())
            val outcome = PolicyApplier.apply(api, PolicyStore(file))

            assertTrue(outcome is PolicyApplier.Outcome.Applied)
            assertEquals(listOf(Ack(7, "applied", null)), api.acks)
            assertEquals(7, PolicyStore(file).load()?.revision)
        } finally {
            file.delete()
        }
    }

    private fun signedPolicy(): JsonObject {
        val canonical = """{"device_owner":{"hardening_profile":"standard"},"rules":{"apps":[]}}"""
        val keyPair = Ed25519.keyPairGenerator().generateKeyPair()
        val signature = sign(keyPair.private, canonical.toByteArray())
        return buildJsonObject {
            put("revision", 7)
            put("canonical", canonical)
            put("sha256", sha256Hex(canonical.toByteArray()))
            put("key_id", "test-key")
            put("signing_key", pem(keyPair.public))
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
