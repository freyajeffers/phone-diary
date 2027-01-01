package com.jeffers.phonediary.admin

import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.ParentCosignature
import com.jeffers.phonediary.security.PinnedParentKey
import com.jeffers.phonediary.security.PolicyEnvelope
import com.jeffers.phonediary.security.TrustedClock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64

/**
 * W12-02C: a latched household's offboarding carries a second signature, and an unanchored
 * clock refuses to judge whether the command is still fresh.
 */
class DeviceOwnerUnenrollerCosignTest {
    @Test
    fun `a latched phone accepts an offboarding co-signed by a pinned parent key`() {
        val parent = freshKeyPair()
        val command = v1Command(parentCosignature("parent-a", parent, V1_CANONICAL))

        assertNull(check(command, latched = true, keys = listOf(pinned("parent-a", parent)), clock = anchored(NOW)))
    }

    @Test
    fun `a latched phone refuses an offboarding with no parent signature at all`() {
        val command = v1Command(null)

        assertEquals(
            "invalid_parent_cosignature",
            check(command, latched = true, keys = listOf(pinned("parent-a")), clock = anchored(NOW)),
        )
    }

    @Test
    fun `a latched phone refuses a parent signature from a key it never pinned`() {
        val parent = freshKeyPair()
        val stranger = freshKeyPair()
        val command =
            v1Command(
                parentCosignature("parent-z", stranger, V1_CANONICAL),
            )

        assertEquals(
            "invalid_parent_cosignature",
            check(command, latched = true, keys = listOf(pinned("parent-a", parent)), clock = anchored(NOW)),
        )
    }

    @Test
    fun `a parent signature over another canonical is refused`() {
        val parent = freshKeyPair()
        val command = v1Command(parentCosignature("parent-a", parent, """{"other":"command"}"""))

        assertEquals(
            "invalid_parent_cosignature",
            check(command, latched = true, keys = listOf(pinned("parent-a", parent)), clock = anchored(NOW)),
        )
    }

    @Test
    fun `an unlatched phone still accepts a single-signed offboarding`() {
        assertNull(check(v1Command(null), latched = false, keys = emptyList(), clock = anchored(NOW)))
    }

    @Test
    fun `an unanchored clock refuses to judge the expiry`() {
        val command = v1Command(null)
        val unanchored = TrustedClock(elapsed = { 1_000L }, wall = { NOW * 1000 }, boot = { 2L })

        assertEquals(
            "trusted_clock_unavailable",
            check(command, latched = false, keys = emptyList(), clock = unanchored),
        )
    }

    @Test
    fun `an anchored clock decides expiry rather than a wall clock`() {
        val expired = v1Command(null, expiresAt = "2026-12-01T18:59:59Z")
        val fresh = v1Command(null)

        assertEquals(
            "authorization_expired",
            check(expired, latched = false, keys = emptyList(), clock = anchored(NOW)),
        )
        assertNull(check(fresh, latched = false, keys = emptyList(), clock = anchored(NOW)))
    }

    @Test
    fun `a v2 authorization is co-signed over the prepared canonical the database produced`() {
        val parent = freshKeyPair()
        val command = v2Command(parentCosignature("parent-a", parent, prepareCanonical()))

        assertNull(check(command, latched = true, keys = listOf(pinned("parent-a", parent)), clock = anchored(NOW)))
    }

    @Test
    fun `a v2 co-signature over the exact prepared canonical verifies when the envelope only names milliseconds`() {
        val parent = freshKeyPair()
        val envelopeExpiry = "2026-12-01T20:00:00.123Z"
        val prepared = prepareCanonical(expiry = "2026-12-01T20:00:00.123456+00:00")
        val command =
            v2Command(
                parentCosignature("parent-a", parent, prepared),
                expiresAt = envelopeExpiry,
                preparedCanonical = prepared,
            )

        assertNull(check(command, latched = true, keys = listOf(pinned("parent-a", parent)), clock = anchored(NOW)))
    }

    @Test
    fun `a prepared canonical naming another command is refused even with a real parent signature`() {
        val parent = freshKeyPair()
        val other = prepareCanonical(commandId = "22222222-2222-2222-2222-222222222222")
        val command =
            v2Command(
                parentCosignature("parent-a", parent, other),
                preparedCanonical = other,
            )

        assertEquals(
            "invalid_parent_cosignature",
            check(command, latched = true, keys = listOf(pinned("parent-a", parent)), clock = anchored(NOW)),
        )
    }

    private fun check(
        command: JsonObject,
        latched: Boolean,
        keys: List<PinnedParentKey>,
        clock: TrustedClock,
    ): String? =
        DeviceOwnerUnenroller.remoteAuthorizationError(
            command = command,
            binding = BINDING,
            nowEpochSeconds = NOW,
            clock = clock,
            custody = CustodyCheck(latched = latched) { id -> keys.firstOrNull { it.parentKeyId == id } },
        )

    private fun v1Command(
        cosignature: ParentCosignature?,
        expiresAt: String = EXPIRES_AT,
    ): JsonObject {
        val authorization =
            JsonObject(
                mapOf(
                    "canonical" to JsonPrimitive(V1_CANONICAL),
                    "signature" to JsonPrimitive("signed"),
                    "sha256" to JsonPrimitive(SHA),
                ),
            )
        val payload = mutableMapOf<String, JsonElement>("authorization" to authorization)
        if (cosignature != null) payload["parent_cosignature"] = cosignatureJson(cosignature)
        return JsonObject(
            mapOf(
                "command_id" to JsonPrimitive(COMMAND_ID),
                "device_id" to JsonPrimitive(BINDING.deviceId),
                "kind" to JsonPrimitive("unenroll_device_owner"),
                "expires_at" to JsonPrimitive(expiresAt),
                "payload" to JsonObject(payload),
            ),
        )
    }

    private fun v2Command(
        cosignature: ParentCosignature,
        expiresAt: String = EXPIRES_AT,
        preparedCanonical: String? = null,
    ): JsonObject {
        val envelope =
            PolicyEnvelope.Unenroll(
                commandId = COMMAND_ID,
                deviceId = BINDING.deviceId,
                deviceKeyFingerprint = BINDING.deviceKeyFingerprint,
                expiresAt = expiresAt,
                familyId = BINDING.familyId,
                kind = "unenroll_device_owner",
                policyKeyId = BINDING.policyKeyId,
                policyRevision = BINDING.policyRevision,
            )
        val signed = (PolicyEnvelope.UNENROLL_DOMAIN + envelope.canonical()).toByteArray()
        val signedPayload = Base64.getEncoder().encodeToString(signed)
        val fields =
            mutableMapOf(
                "canonical" to JsonPrimitive(envelope.canonical()),
                "signature" to JsonPrimitive("signed"),
                "sha256" to JsonPrimitive(SHA),
                "key_id" to JsonPrimitive(BINDING.policyKeyId),
                "envelope_version" to JsonPrimitive(2),
                "signed_payload" to JsonPrimitive(signedPayload),
            )
        if (preparedCanonical != null) fields["prepared_canonical"] = JsonPrimitive(preparedCanonical)
        val authorization = JsonObject(fields)
        return JsonObject(
            mapOf(
                "command_id" to JsonPrimitive(COMMAND_ID),
                "device_id" to JsonPrimitive(BINDING.deviceId),
                "kind" to JsonPrimitive("unenroll_device_owner"),
                "expires_at" to JsonPrimitive(expiresAt),
                "payload" to
                    JsonObject(
                        mapOf("authorization" to authorization, "parent_cosignature" to cosignatureJson(cosignature)),
                    ),
            ),
        )
    }

    /**
     * The canonical `rpc_prepare_unenroll_v1` renders: Postgres orders `jsonb` keys by length
     * then alphabetically and writes `": "` and `", "`. Written out here so the test proves the
     * device rebuilds the same bytes rather than trusting its own serializer.
     */
    private fun prepareCanonical(
        expiry: String = EXPIRES_AT,
        commandId: String = COMMAND_ID,
    ): String =
        """{"kind": "unenroll_device_owner", "device_id": "${BINDING.deviceId}", """ +
            """"command_id": "$commandId", "expires_at": "$expiry", """ +
            """"policy_key_id": "${BINDING.policyKeyId}", "policy_revision": ${BINDING.policyRevision}, """ +
            """"device_key_fingerprint": "${BINDING.deviceKeyFingerprint}"}"""

    private fun cosignatureJson(cosignature: ParentCosignature): JsonObject =
        JsonObject(
            mapOf(
                "parent_key_id" to JsonPrimitive(cosignature.parentKeyId),
                "scheme" to JsonPrimitive(cosignature.scheme),
                "signature_b64" to JsonPrimitive(cosignature.signatureB64),
                "authenticator_data_b64url" to JsonPrimitive(cosignature.authenticatorDataB64Url),
                "client_data_json_b64url" to JsonPrimitive(cosignature.clientDataJsonB64Url),
                "challenge_b64url" to JsonPrimitive(cosignature.challengeB64Url),
            ),
        )

    private fun parentCosignature(
        keyId: String,
        parent: KeyPair,
        canonical: String,
    ): ParentCosignature {
        val bytes = canonical.toByteArray()
        val signature =
            Ed25519.signature().run {
                initSign(parent.private)
                update(bytes)
                sign()
            }
        return ParentCosignature(
            parentKeyId = keyId,
            scheme = PinnedParentKey.SCHEME_ED25519,
            signatureB64 = Base64.getEncoder().encodeToString(signature),
            challengeB64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(bytes)),
        )
    }

    private fun pinned(
        id: String,
        pair: KeyPair = freshKeyPair(),
    ): PinnedParentKey = PinnedParentKey(id, PinnedParentKey.SCHEME_ED25519, pem(pair.public))

    private fun anchored(seconds: Long): TrustedClock =
        TrustedClock(
            elapsed = { 1_000L },
            wall = { seconds * 1000 },
            boot = { 1L },
            anchor =
                TrustedClock.Anchor(
                    trustedWall = seconds * 1000,
                    localWall = seconds * 1000,
                    elapsed = 1_000L,
                    boot = 1L,
                    vouched = true,
                ),
        )

    private fun freshKeyPair(): KeyPair = Ed25519.keyPairGenerator().generateKeyPair()

    private fun pem(publicKey: PublicKey): String =
        "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(publicKey.encoded) +
            "\n-----END PUBLIC KEY-----"

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private companion object {
        const val NOW = 1_796_151_600L
        const val COMMAND_ID = "11111111-1111-1111-1111-111111111111"
        const val EXPIRES_AT = "2026-12-01T20:00:00Z"
        const val SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val BINDING =
            RemoteAuthorizationBinding(
                deviceId = "94949494-9494-9494-9494-949494949494",
                deviceKeyFingerprint = "fp-managed",
                policyRevision = 7,
                policyKeyId = "key-managed",
                familyId = "44444444-4444-4444-4444-444444444444",
            )
        val V1_CANONICAL =
            """{"command_id":"$COMMAND_ID","kind":"unenroll_device_owner","expires_at":"$EXPIRES_AT",""" +
                """"device_id":"${BINDING.deviceId}","device_key_fingerprint":"${BINDING.deviceKeyFingerprint}",""" +
                """"policy_revision":${BINDING.policyRevision},"policy_key_id":"${BINDING.policyKeyId}"}"""
    }
}
