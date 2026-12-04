package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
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
)

/** Result of an attempted clean Device Owner teardown. */
data class UnenrollReport(
    val authorized: Boolean,
    val ownerCleared: Boolean,
    val restoredSystemApps: Int,
    val errors: List<String>,
)

/** PIN-gated, idempotent teardown. Every downstream control is cleared before owner removal. */
object DeviceOwnerUnenroller {
    private const val PREFS = "device_owner_offboarding"
    private const val SALT = "pin_salt"
    private const val DIGEST = "pin_digest"
    private const val ITERATIONS = "pin_iterations"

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
                if (canonical.isNullOrBlank() || signature.isNullOrBlank() || expectedSha.isNullOrBlank()) {
                    "missing_signed_authorization"
                } else {
                    val bound =
                        runCatching {
                            val objectValue =
                                kotlinx.serialization.json.Json
                                    .parseToJsonElement(canonical)
                                    .jsonObject
                            objectValue["command_id"]?.jsonPrimitive?.contentOrNull == commandId &&
                                objectValue["kind"]?.jsonPrimitive?.contentOrNull == kind &&
                                objectValue["expires_at"]?.jsonPrimitive?.contentOrNull == expiresAt &&
                                objectValue["device_id"]?.jsonPrimitive?.contentOrNull == binding.deviceId &&
                                objectValue["device_key_fingerprint"]?.jsonPrimitive?.contentOrNull ==
                                binding.deviceKeyFingerprint &&
                                objectValue["policy_revision"]?.jsonPrimitive?.intOrNull == binding.policyRevision &&
                                objectValue["policy_key_id"]?.jsonPrimitive?.contentOrNull == binding.policyKeyId
                        }.getOrDefault(false)
                    if (bound) null else "authorization_not_bound"
                }
            }
        }
    }

    private val REMOTE_UNENROLL_KINDS = setOf("unenroll_device_owner", "UNENROLL_DEVICE_OWNER")

    fun configurePin(
        context: Context,
        pin: String,
    ) {
        check(DeviceOwnerGuard.isOwner(context)) { "only the Device Owner may configure offboarding" }
        val hash = DeviceOwnerPin.hash(pin)
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(SALT, hash.saltHex)
            .putString(DIGEST, hash.digestHex)
            .putInt(ITERATIONS, hash.iterations)
            .apply()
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
            )
        val authorizationError = remoteAuthorizationError(command, binding)
        if (authorizationError != null) {
            return UnenrollReport(false, false, 0, listOf(authorizationError))
        }
        val payload = command["payload"] as? JsonObject
        val authorization = payload?.get("authorization") as? JsonObject
        val canonical = authorization?.get("canonical")?.jsonPrimitive?.contentOrNull
        val signature = authorization?.get("signature")?.jsonPrimitive?.contentOrNull
        val expectedSha = authorization?.get("sha256")?.jsonPrimitive?.contentOrNull
        val authorizationKeyId = authorization?.get("key_id")?.jsonPrimitive?.contentOrNull
        if (canonical == null ||
            signature == null ||
            expectedSha == null ||
            authorizationKeyId == null ||
            authorizationKeyId != stored.keyId
        ) {
            return UnenrollReport(false, false, 0, listOf("invalid_signed_authorization"))
        }
        if (
            !PolicyEnvelopeCheck
                .verify(
                    stored.signingKeyPem,
                    canonical.toByteArray(),
                    signature,
                    expectedSha,
                    ::sha256Hex,
                ).let { it is PolicyEnvelopeCheck.Result.Valid }
        ) {
            return UnenrollReport(false, false, 0, listOf("invalid_signed_authorization"))
        }
        return DeviceOwnerLifecycleCoordinator.withLock { teardown(context) }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun hasConfiguredPin(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(SALT) &&
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(DIGEST)

    fun unenroll(
        context: Context,
        pin: String,
    ): UnenrollReport =
        DeviceOwnerLifecycleCoordinator.withLock {
            if (!DeviceOwnerGuard.isOwner(context)) {
                return@withLock UnenrollReport(
                    false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("not_device_owner"),
                )
            }
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stored =
                storedPin(preferences)
                    ?: return@withLock UnenrollReport(
                        false,
                        ownerCleared = false,
                        restoredSystemApps = 0,
                        errors = listOf("offboarding_pin_not_configured"),
                    )
            if (!DeviceOwnerPin.verify(pin, stored)) {
                CaptureLog.forContext(context).record("DO_UNENROLL_REJECTED", "The offboarding PIN did not match")
                return@withLock UnenrollReport(
                    false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("invalid_pin"),
                )
            }
            teardown(context)
        }

    private fun teardown(context: Context): UnenrollReport {
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return UnenrollReport(true, false, 0, listOf("device_policy_unavailable"))
        val state = DeviceOwnerStateLedger.read(context)
        if (
            !DeviceOwnerStateLedger.baselinesReady(
                state,
                requireUserControl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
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
            DeviceOwnerFeatureGate.clear(context)
            context
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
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

    private fun storedPin(preferences: SharedPreferences): DeviceOwnerPinHash? {
        val salt = preferences.getString(SALT, null) ?: return null
        val digest = preferences.getString(DIGEST, null) ?: return null
        val iterations = preferences.getInt(ITERATIONS, DeviceOwnerPin.ITERATIONS)
        return DeviceOwnerPinHash(salt, digest, iterations)
    }
}
