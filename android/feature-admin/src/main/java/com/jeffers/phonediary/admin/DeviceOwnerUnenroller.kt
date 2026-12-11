package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.PolicyEnvelopeV2
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.security.PolicyEnvelopeCheck
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.time.Instant

/** Identity and pinned policy state that a remote offboarding authorization must name. */
data class RemoteAuthorizationBinding(
    val deviceId: String,
    val deviceKeyFingerprint: String,
    val policyRevision: Int,
    val policyKeyId: String,
    /** v2 only: the envelope names a family, and it has to be this phone's (R10-05). */
    val familyId: String = "",
)

/**
 * The envelope versions this build can verify.
 *
 * v1 signs a canonical object with no tag; v2 signs `PD_UNENROLL_V1\0` plus that object with
 * the family and the version inside it. Both are accepted here because a family only becomes
 * v2-only at the fleet cutover (`KB-S0-2B`), and a phone that refused v1 early would be a phone
 * whose parent could not offboard it.
 */
object PolicyEnvelopeVersion {
    const val V1: Int = 1
    const val V2: Int = 2
}

/** Result of an attempted clean Device Owner teardown. */
data class UnenrollReport(
    val authorized: Boolean,
    val ownerCleared: Boolean,
    val restoredSystemApps: Int,
    val errors: List<String>,
)

enum class UnenrollStep {
    RESTORE_RESTRICTIONS,
    RESTORE_SYSTEM_APPS,
    RESTORE_PACKAGES,
    RESTORE_POLICY_SETTINGS,
    RESTORE_LOCK_TASK,
    RESTORE_PRIVATE_DNS,
    RESTORE_VPN,
    RESTORE_FRP,
    RELEASE_GUARDRAILS,
    CLEAR_DEVICE_OWNER,
}

/** Parent-portal-authorized, idempotent teardown. Every downstream control is cleared before owner removal. */
object DeviceOwnerUnenroller {
    private const val LEGACY_LOCAL_OFFBOARDING_PREFS = "device_owner_offboarding"

    fun teardownPlan(): List<UnenrollStep> =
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
        )

    /**
     * Validates the non-cryptographic shape and freshness of a remote offboarding command.
     * The caller must still verify the authorization signature against the pinned policy key.
     */
    fun remoteAuthorizationError(
        command: JsonObject,
        binding: RemoteAuthorizationBinding,
        nowEpochSeconds: Long = Instant.now().epochSecond,
    ): String? {
        val commandId = command["command_id"]?.jsonPrimitive?.contentOrNull
        val commandDeviceId = command["device_id"]?.jsonPrimitive?.contentOrNull
        val kind = command["kind"]?.jsonPrimitive?.contentOrNull
        val expiresAt = command["expires_at"]?.jsonPrimitive?.contentOrNull
        val expiry = expiresAt?.let { value -> runCatching { Instant.parse(value) }.getOrNull() }
        val authorization =
            (command["payload"] as? JsonObject)?.get("authorization") as? JsonObject
        return when {
            commandId.isNullOrBlank() -> "missing_command_id"
            commandDeviceId.isNullOrBlank() -> "missing_device_id"
            commandDeviceId != binding.deviceId -> "command_not_for_device"
            kind.isNullOrBlank() -> "missing_command_kind"
            kind !in REMOTE_UNENROLL_KINDS -> "unsupported_unenroll_kind"
            expiresAt.isNullOrBlank() -> "missing_expires_at"
            expiry == null -> "invalid_expires_at"
            !expiry.isAfter(Instant.ofEpochSecond(nowEpochSeconds)) -> "authorization_expired"
            authorization == null -> "missing_signed_authorization"
            else -> {
                val canonical = authorization["canonical"]?.jsonPrimitive?.contentOrNull
                val signature = authorization["signature"]?.jsonPrimitive?.contentOrNull
                val expectedSha = authorization["sha256"]?.jsonPrimitive?.contentOrNull
                val version = envelopeVersionOf(authorization)
                val signedPayload = authorization["signed_payload"]?.jsonPrimitive?.contentOrNull
                when {
                    version == null -> "unknown_envelope_version"
                    // A v2 authorization without its signed bytes is not a v2 authorization:
                    // the tag and the envelope are the whole difference, so verifying the
                    // canonical object instead would check nothing that says "offboarding".
                    version == PolicyEnvelopeVersion.V2 && signedPayload.isNullOrBlank() -> "missing_signed_payload"
                    canonical.isNullOrBlank() || signature.isNullOrBlank() || expectedSha.isNullOrBlank() ->
                        "missing_signed_authorization"
                    else -> {
                        val bound =
                            runCatching {
                                val objectValue =
                                    kotlinx.serialization.json.Json
                                        .parseToJsonElement(canonical)
                                        .jsonObject
                                val shared =
                                    objectValue["command_id"]?.jsonPrimitive?.contentOrNull == commandId &&
                                        objectValue["kind"]?.jsonPrimitive?.contentOrNull == kind &&
                                        objectValue["expires_at"]?.jsonPrimitive?.contentOrNull == expiresAt &&
                                        objectValue["device_id"]?.jsonPrimitive?.contentOrNull == binding.deviceId &&
                                        objectValue["device_key_fingerprint"]?.jsonPrimitive?.contentOrNull ==
                                        binding.deviceKeyFingerprint &&
                                        objectValue["policy_revision"]?.jsonPrimitive?.intOrNull == binding.policyRevision &&
                                        objectValue["policy_key_id"]?.jsonPrimitive?.contentOrNull == binding.policyKeyId
                                // v2 names the family as well. The server checks it too; the
                                // phone is the enforcement point, so it checks it here.
                                shared &&
                                    (
                                        version == PolicyEnvelopeVersion.V1 ||
                                            objectValue["family_id"]?.jsonPrimitive?.contentOrNull == binding.familyId
                                    )
                            }.getOrDefault(false)
                        if (bound) null else "authorization_not_bound"
                    }
                }
            }
        }
    }

    private val REMOTE_UNENROLL_KINDS = setOf("unenroll_device_owner", "UNENROLL_DEVICE_OWNER")

    /** True only when the parent portal can issue a bound, signed offboarding command. */
    fun hasRemoteOffboardingBinding(context: Context): Boolean {
        context.deleteSharedPreferences(LEGACY_LOCAL_OFFBOARDING_PREFS)
        return runCatching {
            val enrollment = DeviceStore(context).load() ?: return@runCatching false
            val policy = PolicyStore(context).load() ?: return@runCatching false
            enrollment.deviceId.isNotBlank() &&
                enrollment.keyFingerprint.isNotBlank() &&
                policy.keyId.isNotBlank() &&
                policy.signingKeyPem.isNotBlank()
        }.getOrDefault(false)
    }

    /**
     * Remote offboarding requires a signature from the currently pinned policy key. The
     * command id and kind are bound into the signed canonical object so a valid authorization
     * cannot be replayed for a different command.
     */
    fun unenrollRemote(
        context: Context,
        command: JsonObject,
    ): UnenrollReport {
        context.deleteSharedPreferences(LEGACY_LOCAL_OFFBOARDING_PREFS)
        if (!DeviceOwnerGuard.isOwner(context)) {
            return UnenrollReport(false, false, 0, listOf("not_device_owner"))
        }
        val enrollment =
            DeviceStore(context)
                .load()
                ?: return UnenrollReport(false, false, 0, listOf("no_device_identity"))
        val stored =
            PolicyStore(context)
                .load()
                ?: return UnenrollReport(false, false, 0, listOf("no_pinned_policy_key"))
        val binding =
            RemoteAuthorizationBinding(
                deviceId = enrollment.deviceId,
                deviceKeyFingerprint = enrollment.keyFingerprint,
                policyRevision = stored.revision,
                policyKeyId = stored.keyId,
                familyId = enrollment.familyId,
            )
        val authorizationError = remoteAuthorizationError(command, binding)
        if (authorizationError != null) {
            return UnenrollReport(false, false, 0, listOf(authorizationError))
        }
        val payload = command["payload"] as? JsonObject
        val authorization = payload?.get("authorization") as? JsonObject ?: return refusal()
        val canonical = authorization["canonical"]?.jsonPrimitive?.contentOrNull
        val signature = authorization["signature"]?.jsonPrimitive?.contentOrNull
        val expectedSha = authorization["sha256"]?.jsonPrimitive?.contentOrNull
        val authorizationKeyId = authorization["key_id"]?.jsonPrimitive?.contentOrNull
        if (canonical == null || signature == null || expectedSha == null || authorizationKeyId != stored.keyId) {
            return refusal()
        }

        when (envelopeVersionOf(authorization)) {
            PolicyEnvelopeVersion.V1 -> {
                // The v1 signature is over the canonical object itself.
                val check =
                    PolicyEnvelopeCheck.verify(
                        stored.signingKeyPem,
                        canonical.toByteArray(),
                        signature,
                        expectedSha,
                        ::sha256Hex,
                    )
                if (check is PolicyEnvelopeCheck.Result.Invalid) return refusal()
            }
            PolicyEnvelopeVersion.V2 -> {
                val signedPayload = authorization["signed_payload"]?.jsonPrimitive?.contentOrNull ?: return refusal()
                val parsed =
                    when (val result = PolicyEnvelopeV2.parseUnenroll(signedPayload)) {
                        is PolicyEnvelopeV2.ParsedUnenroll.Authorization -> result
                        is PolicyEnvelopeV2.ParsedUnenroll.Invalid -> return refusal()
                    }
                // The hash the server queued is the hash of the bytes it signed, so a payload
                // swapped after the queue RPC checked it fails here.
                if (!sha256Hex(parsed.signedBytes).equals(expectedSha, ignoreCase = true)) return refusal()
                val envelope = parsed.envelope
                if (envelope.familyId != binding.familyId || envelope.policyKeyId != stored.keyId) return refusal()
                val signatureFailure =
                    PolicyEnvelopeCheck.checkSignature(stored.signingKeyPem, parsed.signedBytes, signature)
                if (signatureFailure != null) return refusal()
            }
            null -> return refusal()
        }
        return DeviceOwnerLifecycleCoordinator.withLock { teardown(context) }
    }

    /** One refusal for every cryptographic failure: which check failed is not the parent's business. */
    private fun refusal(): UnenrollReport = UnenrollReport(false, false, 0, listOf("invalid_signed_authorization"))

    /**
     * The authorization's envelope version, or null when it names one this build does not know.
     *
     * Absent means v1, because that is what every authorization written before v2 looked like.
     */
    private fun envelopeVersionOf(authorization: JsonObject): Int? =
        when (
            authorization["envelope_version"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toIntOrNull()
                ?: PolicyEnvelopeVersion.V1
        ) {
            PolicyEnvelopeVersion.V1 -> PolicyEnvelopeVersion.V1
            PolicyEnvelopeVersion.V2 -> PolicyEnvelopeVersion.V2
            else -> null
        }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun teardown(context: Context): UnenrollReport {
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return UnenrollReport(true, false, 0, listOf("device_policy_unavailable"))
        val state = DeviceOwnerStateLedger.read(context)
        if (
            !DeviceOwnerStateLedger.baselinesReady(
                state,
                requireUserControl = UserControlSupport.available(),
            )
        ) {
            return UnenrollReport(true, false, 0, listOf("device_owner_baseline_unavailable"))
        }
        val errors = mutableListOf<String>()
        var restored = 0

        runStep(errors, "restore_restrictions") {
            errors += DeviceOwnerStateRestorer.restoreRestrictions(context)
        }
        runStep(errors, "restore_system_apps") {
            val result = DeviceOwnerSystemAppRestorer.restoreSystemAppsResult(context)
            restored = result.restored
            errors += result.errors
        }
        runStep(errors, "restore_packages") {
            errors += DeviceOwnerStateRestorer.restorePackages(context)
        }
        runStep(errors, "restore_policy_settings") {
            errors += DeviceOwnerStateRestorer.restorePolicySettings(context)
        }
        runStep(errors, "restore_lock_task") {
            DeviceOwnerScheduleCoordinator.cancel(context)
            check(DeviceOwnerStateRestorer.restoreLockTaskPackages(context)) { "restore_lock_task_failed" }
        }
        runStep(errors, "restore_private_dns") {
            errors += DeviceOwnerNetworkStateRestorer.restorePrivateDns(context)
        }
        runStep(errors, "restore_vpn") {
            errors += DeviceOwnerNetworkStateRestorer.restoreVpn(context)
        }
        runStep(errors, "restore_frp") {
            errors += DeviceOwnerNetworkStateRestorer.restoreFrp(context)
        }
        // The browser configuration, the Wi-Fi floor and Android's update policy are owned by
        // this app only while it is the owner. They must be released before ownership goes
        // away, because after `clearDeviceOwnerApp()` there is no call that can take them off.
        runStep(errors, "release_guardrails") {
            errors += DeviceOwnerGuardrailRestorer.release(context)
        }

        if (errors.isNotEmpty()) {
            CaptureLog.forContext(context).record(
                "DO_UNENROLL_BLOCKED",
                "Device Owner retained because owned state could not be restored",
            )
            return UnenrollReport(true, false, restored, errors)
        }

        var ownerCleared = false
        runStep(errors, "clear_device_owner") {
            // This must be the final DPM operation: an app cannot repair restrictions once
            // clearDeviceOwnerApp() has returned.
            manager.clearDeviceOwnerApp(context.packageName)
            ownerCleared = !DeviceOwnerGuard.isOwner(context)
        }
        if (ownerCleared) {
            DeviceOwnerStateLedger.clear(context)
            CaptureLog.forContext(context).record(
                "DO_UNENROLLED",
                "Device Owner cleared after captured state was restored",
            )
        }
        return UnenrollReport(true, ownerCleared, restored, errors)
    }

    private fun runStep(
        errors: MutableList<String>,
        name: String,
        block: () -> Unit,
    ) {
        runCatching(block).onFailure { errors += "$name:${it.message ?: "failed"}" }
    }
}
