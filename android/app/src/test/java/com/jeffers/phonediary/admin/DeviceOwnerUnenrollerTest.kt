package com.jeffers.phonediary.admin

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceOwnerUnenrollerTest {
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
                UnenrollStep.RELEASE_GUARDRAILS,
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

    // -----------------------------------------------------------------------------------
    // R10-05: the offboarding authorization is accepted in both envelope versions.
    //
    // v1 signs a canonical object with no tag; v2 signs `PD_UNENROLL_V1\0` plus an envelope
    // that also names the family. Both are accepted until the fleet cutover, and neither is
    // accepted with a partial set of the fields it is supposed to bind.
    // -----------------------------------------------------------------------------------

    @Test
    fun `a v2 authorization is bound by its family as well as its device`() {
        val binding = expectedBinding()

        assertNull(DeviceOwnerUnenroller.remoteAuthorizationError(remoteCommandV2(), binding, NOW_EPOCH_SECONDS))
        assertEquals(
            "authorization_not_bound",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommandV2(familyId = "33333333-3333-3333-3333-333333333333"),
                binding,
                NOW_EPOCH_SECONDS,
            ),
        )
    }

    @Test
    fun `a v2 authorization without its signed bytes is refused rather than read as v1`() {
        // The tag and the envelope are the whole difference between v2 and v1. Falling back to
        // the canonical object would verify a payload that never said "offboarding".
        assertEquals(
            "missing_signed_payload",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommandV2(signedPayload = null),
                expectedBinding(),
                NOW_EPOCH_SECONDS,
            ),
        )
    }

    @Test
    fun `an envelope version this build does not know is refused`() {
        assertEquals(
            "unknown_envelope_version",
            DeviceOwnerUnenroller.remoteAuthorizationError(
                remoteCommandV2(envelopeVersion = 9),
                expectedBinding(),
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
            familyId = "44444444-4444-4444-4444-444444444444",
        )

    private fun remoteCommandV2(
        familyId: String = "44444444-4444-4444-4444-444444444444",
        signedPayload: String? = "U0QtVU5FTlJPTExfVjE=",
        envelopeVersion: Int = 2,
    ): JsonObject {
        val commandId = "11111111-1111-1111-1111-111111111111"
        val expiresAt = "2026-12-01T20:00:00Z"
        val canonical =
            """{"command_id":"$commandId","device_id":"94949494-9494-9494-9494-949494949494","device_key_fingerprint":"fp-managed","envelope_version":2,"expires_at":"$expiresAt","family_id":"$familyId","kind":"unenroll_device_owner","policy_key_id":"key-managed","policy_revision":7}"""
        val fields =
            mutableMapOf(
                "canonical" to JsonPrimitive(canonical),
                "signature" to JsonPrimitive("signed"),
                "sha256" to JsonPrimitive(SHA),
                "key_id" to JsonPrimitive("key-managed"),
                "envelope_version" to JsonPrimitive(envelopeVersion),
            )
        if (signedPayload != null) fields["signed_payload"] = JsonPrimitive(signedPayload)
        return JsonObject(
            mapOf(
                "command_id" to JsonPrimitive(commandId),
                "device_id" to JsonPrimitive("94949494-9494-9494-9494-949494949494"),
                "kind" to JsonPrimitive("unenroll_device_owner"),
                "expires_at" to JsonPrimitive(expiresAt),
                "payload" to JsonObject(mapOf("authorization" to JsonObject(fields))),
            ),
        )
    }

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
        const val SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    }
}
