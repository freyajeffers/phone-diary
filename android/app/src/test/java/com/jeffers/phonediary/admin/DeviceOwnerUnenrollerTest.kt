package com.jeffers.phonediary.admin

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerUnenrollerTest {
    @Test
    fun `PIN verifier accepts only the configured PIN`() {
        val stored = DeviceOwnerPin.hash("4826", byteArrayOf(1, 2, 3, 4))

        assertTrue(DeviceOwnerPin.verify("4826", stored))
        assertFalse(DeviceOwnerPin.verify("4827", stored))
        assertFalse(DeviceOwnerPin.verify("4826 ", stored))
    }

    @Test
    fun `teardown plan clears downstream controls before owner`() {
        assertEquals(
            listOf(
                UnenrollStep.RESTORE_RESTRICTIONS,
                UnenrollStep.RESTORE_SYSTEM_APPS,
                UnenrollStep.RESTORE_PACKAGES,
                UnenrollStep.RESTORE_POLICY_SETTINGS,
                UnenrollStep.RESTORE_LOCK_TASK,
                UnenrollStep.RESTORE_PRIVATE_DNS,
                UnenrollStep.RESTORE_VPN,
                UnenrollStep.RESTORE_FRP,
                UnenrollStep.CLEAR_DEVICE_OWNER,
            ),
            DeviceOwnerUnenroller.teardownPlan(),
        )
    }

    @Test
    fun `remote authorization binds command to device identity and pinned policy`() {
        val binding = expectedBinding()

        assertNull(DeviceOwnerUnenroller.remoteAuthorizationError(remoteCommand(), binding, NOW_EPOCH_SECONDS))
        assertEquals(
            "authorization_not_bound",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(canonicalDeviceId = "22222222-2222-2222-2222-222222222222"),
                binding,
                NOW_EPOCH_SECONDS,
            ),
        )
        assertEquals(
            "authorization_not_bound",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(canonicalPolicyRevision = 8),
                binding,
                NOW_EPOCH_SECONDS,
            ),
        )
        assertEquals(
            "authorization_not_bound",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(canonicalDeviceKeyFingerprint = "other-device-key"),
                binding,
                NOW_EPOCH_SECONDS,
            ),
        )
        assertEquals(
            "authorization_not_bound",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(canonicalPolicyKeyId = "retired-key"),
                binding,
                NOW_EPOCH_SECONDS,
            ),
        )
    }

    @Test
    fun `remote authorization requires the lifecycle kind and an unexpired bound expiry`() {
        val binding = expectedBinding()

        assertEquals(
            "unsupported_unenroll_kind",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(kind = "check_update"),
                binding,
                NOW_EPOCH_SECONDS,
            ),
        )
        assertEquals(
            "authorization_expired",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(expiresAt = "2026-12-01T18:59:59Z"),
                binding,
                NOW_EPOCH_SECONDS,
            ),
        )
        assertEquals(
            "authorization_not_bound",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(canonicalExpiresAt = "2026-12-01T21:00:00Z"),
                binding,
                NOW_EPOCH_SECONDS,
            ),
        )
    }

    private fun expectedBinding() =
        RemoteAuthorizationBinding(
            deviceId = "94949494-9494-9494-9494-949494949494",
            deviceKeyFingerprint = "fp-managed",
            policyRevision = 7,
            policyKeyId = "key-managed",
        )

    private fun remoteCommand(
        kind: String = "unenroll_device_owner",
        expiresAt: String = "2026-12-01T20:00:00Z",
        canonicalExpiresAt: String = expiresAt,
        canonicalDeviceId: String = "94949494-9494-9494-9494-949494949494",
        canonicalDeviceKeyFingerprint: String = "fp-managed",
        canonicalPolicyRevision: Int = 7,
        canonicalPolicyKeyId: String = "key-managed",
    ): JsonObject {
        val commandId = "11111111-1111-1111-1111-111111111111"
        val canonical =
            """{"command_id":"$commandId","kind":"$kind","expires_at":"$canonicalExpiresAt","device_id":"$canonicalDeviceId","device_key_fingerprint":"$canonicalDeviceKeyFingerprint","policy_revision":$canonicalPolicyRevision,"policy_key_id":"$canonicalPolicyKeyId"}"""
        val authorization =
            JsonObject(
                mapOf(
                    "canonical" to JsonPrimitive(canonical),
                    "signature" to JsonPrimitive("signed"),
                    "sha256" to
                        JsonPrimitive(
                            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                        ),
                ),
            )
        return JsonObject(
            mapOf(
                "command_id" to JsonPrimitive(commandId),
                "device_id" to JsonPrimitive(expectedBinding().deviceId),
                "kind" to JsonPrimitive(kind),
                "expires_at" to JsonPrimitive(expiresAt),
                "payload" to JsonObject(mapOf("authorization" to authorization)),
            ),
        )
    }

    private companion object {
        const val NOW_EPOCH_SECONDS = 1796151600L
    }
}
