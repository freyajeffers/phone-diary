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
                UnenrollStep.CLEAR_RESTRICTIONS,
                UnenrollStep.RESTORE_SYSTEM_APPS,
                UnenrollStep.RESTORE_PACKAGES,
                UnenrollStep.CLEAR_LOCK_TASK,
                UnenrollStep.CLEAR_PRIVATE_DNS,
                UnenrollStep.CLEAR_VPN,
                UnenrollStep.CLEAR_FRP,
                UnenrollStep.CLEAR_DEVICE_OWNER,
            ),
            DeviceOwnerUnenroller.teardownPlan(),
        )
    }

    @Test
    fun `remote authorization requires the lifecycle kind and an unexpired bound expiry`() {
        val valid = remoteCommand()

        assertNull(DeviceOwnerUnenroller.remoteAuthorizationError(valid, NOW_EPOCH_SECONDS))
        assertEquals(
            "unsupported_unenroll_kind",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(kind = "check_update"),
                NOW_EPOCH_SECONDS,
            ),
        )
        assertEquals(
            "authorization_expired",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(expiresAt = "2026-12-01T18:59:59Z"),
                NOW_EPOCH_SECONDS,
            ),
        )
        assertEquals(
            "authorization_not_bound",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommand(canonicalExpiresAt = "2026-12-01T21:00:00Z"),
                NOW_EPOCH_SECONDS,
            ),
        )
    }

    private fun remoteCommand(
        kind: String = "unenroll_device_owner",
        expiresAt: String = "2026-12-01T20:00:00Z",
        canonicalExpiresAt: String = expiresAt,
    ): JsonObject {
        val commandId = "11111111-1111-1111-1111-111111111111"
        val canonical =
            """{"command_id":"$commandId","kind":"$kind","expires_at":"$canonicalExpiresAt"}"""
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
