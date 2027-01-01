package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CustodyLatch
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.PinnedParentKeys
import com.jeffers.phonediary.data.PolicyEnvelopeV2
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.StoredPolicy
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.security.PinnedParentKey
import com.jeffers.phonediary.security.PolicyEnvelopeCheck
import com.jeffers.phonediary.security.TrustedClock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

/**
 * The custody facts an offboarding check asks about (W12-02C).
 *
 * A class rather than a bare boolean so the lookup is part of the same value: a caller that
 * says "latched" must also say which keys may co-sign, and production's answer is the set
 * pinned in the encrypted store — never a key from the command.
 */
class CustodyCheck(
    val latched: Boolean,
    val pinnedKey: (String) -> PinnedParentKey? = PinnedParentKeys::lookup,
)

/** Result of an attempted clean Device Owner teardown. */
data class UnenrollReport(
    val authorized: Boolean,
    val ownerCleared: Boolean,
    val restoredSystemApps: Int,
    val errors: List<String>,
    /**
     * True when the phone's own identity is gone as well: the enrollment erased, and the
     * Keystore wrapping key destroyed with it.
     *
     * [ownerCleared] is about Device Owner policy; this is about the secrets. They fail
     * separately (a baseline that cannot be restored keeps ownership, while the seed and the
     * session can still be erased), and a caller that reported one as the other would tell a
     * family their phone was unenrolled while its break-glass seed was still on disk.
     */
    val enrollmentCleared: Boolean = false,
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
     *
     * Two questions rather than one nested `when`: the header is what must be right before a
     * signature is worth checking, and the signed part is what the signature has to bind.
     *
     * @param clock when supplied, the only time source allowed (W12-02C): an unanchored clock
     *   cannot tell whether the command is still fresh, so the command is refused rather than
     *   judged against a wall clock the child can move.
     * @param custody when the family has latched split custody, the command also needs the other
     *   parent's signature over the same canonical bytes, verified against a locally pinned key.
     */
    @Suppress("LongParameterList")
    fun remoteAuthorizationError(
        command: JsonObject,
        binding: RemoteAuthorizationBinding,
        nowEpochSeconds: Long = Instant.now().epochSecond,
        clock: TrustedClock? = null,
        custody: CustodyCheck? = null,
    ): String? {
        if (clock != null && !clock.isAnchored()) return TRUSTED_CLOCK_UNAVAILABLE
        val nowSeconds = clock?.nowMillis()?.div(1000) ?: nowEpochSeconds
        val header = headerRefusal(command, binding.deviceId, nowSeconds)
        val structural = header ?: authorizationRefusal(command, binding)
        if (structural != null) return structural
        return if (custody?.latched == true) {
            ParentUnenrollAuthorization.refusal(command, custody.pinnedKey)
        } else {
            null
        }
    }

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
        val enrollment = DeviceStore(context).load()
        val stored = PolicyStore(context).load()
        val missing =
            when {
                !DeviceOwnerGuard.isOwner(context) -> "not_device_owner"
                enrollment == null -> "no_device_identity"
                stored == null -> "no_pinned_policy_key"
                else -> null
            }
        if (enrollment == null || stored == null || missing != null) {
            return UnenrollReport(false, false, 0, listOf(missing ?: "no_device_identity"))
        }
        val binding =
            RemoteAuthorizationBinding(
                deviceId = enrollment.deviceId,
                deviceKeyFingerprint = enrollment.keyFingerprint,
                policyRevision = stored.revision,
                policyKeyId = stored.keyId,
                familyId = enrollment.familyId,
            )
        val clock = runCatching { PauseStore(context).clock() }.getOrNull()
        if (clock == null) {
            return UnenrollReport(false, false, 0, listOf(TRUSTED_CLOCK_UNAVAILABLE))
        }
        val authorizationError =
            remoteAuthorizationError(
                command = command,
                binding = binding,
                clock = clock,
                custody = CustodyCheck(latched = CustodyLatch.latched(), pinnedKey = PinnedParentKeys::lookup),
            )
        if (authorizationError != null) {
            return UnenrollReport(false, false, 0, listOf(authorizationError))
        }
        val document = command.authorizationDocument()
        if (document == null || !authorizationVerifies(document, stored, binding)) return refusal()
        val teardownReport = DeviceOwnerLifecycleCoordinator.withLock { teardown(context) }
        return revokeEnrollment(context, teardownReport)
    }

    /**
     * Revokes this phone's enrollment after the authorization above has already verified.
     *
     * The teardown is the same one a portal unenroll runs, and it is deliberately
     * idempotent: a phone that was already released, or a command that arrives twice
     * because the acknowledgement was lost, must end in the same state and must not fail
     * the second time. [revokeEnrollment] then erases the identity half in the one order
     * that cannot strand a secret.
     *
     */
    fun revokeEnrollment(
        context: Context,
        report: UnenrollReport,
    ): UnenrollReport {
        // The identity is what lets the portal reach this phone again: performSyncOnce()
        // returns immediately without it, and unenrollRemote() rejects a request without it.
        // So it is erased only once ownership is really gone -- otherwise a phone that is
        // still managed would be left with no way to finish (owner teardown retained the
        // role because a baseline was unavailable or a restore failed).
        if (!report.ownerCleared) {
            return report.copy(
                errors = report.errors + "enrollment_retained_until_owner_released",
                enrollmentCleared = false,
            )
        }
        val revocation = EnrollmentRevocation.revoke(context)
        return UnenrollReport(
            authorized = report.authorized,
            ownerCleared = report.ownerCleared,
            restoredSystemApps = report.restoredSystemApps,
            errors = (report.errors + revocation).distinct(),
            enrollmentCleared = revocation.isEmpty(),
        )
    }

    /** One refusal for every cryptographic failure: which check failed is not the parent's business. */
    private fun refusal(): UnenrollReport = UnenrollReport(false, false, 0, listOf("invalid_signed_authorization"))

    /**
     * Releases Device Owner at the graduation date without a parent's signature.
     *
     * The whole point of `graduation_at` is that at eighteen the decision stops being the
     * parent's. A path that still required a parent co-signature would be a promise the family
     * can break by doing nothing, which is exactly the trap R10-ADV8-05 describes: an
     * eighteen-year-old held by a refusal to sign.
     *
     * Nothing else is relaxed. The teardown is the same one a signed offboarding runs, so the
     * restrictions, the permitted accessibility lock, the launcher pin, FRP and the browser
     * bundle all come off in the same order and the same read-back.
     *
     * @return a report whose `authorized` is false and whose `errors` says why when the date has
     *   not arrived. The caller shows that to the child; it is not an error state.
     */
    fun unenrollSelf(context: Context): UnenrollReport {
        context.deleteSharedPreferences(LEGACY_LOCAL_OFFBOARDING_PREFS)
        if (!DeviceOwnerGuard.isOwner(context)) {
            return UnenrollReport(false, false, 0, listOf("not_device_owner"))
        }
        val graduation = DeviceStore(context).load()?.graduationAt.orEmpty()
        val trustedClock = runCatching { PauseStore(context).clock() }.getOrNull()
        if (trustedClock == null || !trustedClock.isAnchored()) {
            return UnenrollReport(false, false, 0, listOf(TRUSTED_CLOCK_UNAVAILABLE))
        }
        when (GraduationGate.decision(graduation, trustedClock)) {
            GraduationGate.Decision.NotSet ->
                return UnenrollReport(false, false, 0, listOf("graduation_date_not_set"))
            is GraduationGate.Decision.NotYet ->
                return UnenrollReport(false, false, 0, listOf("graduation_date_not_reached:$graduation"))
            is GraduationGate.Decision.MayGraduate -> Unit
            // Unreachable while the clock above is anchored, and refused rather than assumed:
            // a decision that cannot be read is not a permission.
            GraduationGate.Decision.ClockUntrusted ->
                return UnenrollReport(false, false, 0, listOf(TRUSTED_CLOCK_UNAVAILABLE))
        }
        return DeviceOwnerLifecycleCoordinator.withLock {
            CaptureLog.forContext(context).record(
                "DO_SELF_GRADUATED",
                "Device Owner released on the graduation date written when this phone was paired",
            )
            teardown(context)
        }
    }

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
            // The bedtime camera switch is released here for the same reason: it is owned
            // state, and after clearDeviceOwnerApp() nothing can turn it back on.
            if (!CameraPause.release(context)) errors += "release_camera_failed"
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
            @Suppress("DEPRECATION")
            manager.clearDeviceOwnerApp(context.packageName)
            ownerCleared = !DeviceOwnerGuard.isOwner(context)
        }
        if (ownerCleared) {
            DeviceOwnerStateLedger.clear(context)
            CaptureLog.forContext(context).record(
                "DO_UNENROLLED",
                "Device Owner cleared after captured state was restored",
            )
        } else {
            // The final removal did not happen. The marker is stable so the UI can say the
            // system refused rather than leaving a restore error to imply the phone was
            // released; ownership stays, and the phone remains managed with every rule in
            // place. `unenrollSelf` never erases the identity in this state.
            errors += "clear_device_owner_rejected"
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

/** A clock that cannot prove the time may not judge whether a command has expired. */
private const val TRUSTED_CLOCK_UNAVAILABLE = "trusted_clock_unavailable"

/** The types a remote offboarding command may claim; anything else is not an unenroll. */
private val REMOTE_UNENROLL_KINDS = setOf("unenroll_device_owner", "UNENROLL_DEVICE_OWNER")

/** The text of a JSON field, or null when it is absent or is not a primitive. */
private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

/** The signed authorization inside a command's payload, or null when the command has none. */
private fun JsonObject.authorizationDocument(): JsonObject? {
    val payload = this["payload"] as? JsonObject
    return payload?.get("authorization") as? JsonObject
}

/**
 * The authorization's envelope version, or null when it names one this build does not know.
 *
 * Absent means v1, because that is what every authorization written before v2 looked like.
 */
private fun envelopeVersionOf(document: JsonObject): Int? =
    when (document.text("envelope_version")?.toIntOrNull() ?: PolicyEnvelopeVersion.V1) {
        PolicyEnvelopeVersion.V1 -> PolicyEnvelopeVersion.V1
        PolicyEnvelopeVersion.V2 -> PolicyEnvelopeVersion.V2
        else -> null
    }

/** Everything in the command header that has to be right before a signature is worth checking. */
private fun headerRefusal(
    command: JsonObject,
    deviceId: String,
    nowEpochSeconds: Long,
): String? {
    val commandDeviceId = command.text("device_id").orEmpty()
    val kind = command.text("kind").orEmpty()
    val expiresAt = command.text("expires_at").orEmpty()
    val expiry = runCatching { Instant.parse(expiresAt) }.getOrNull()
    return when {
        command.text("command_id").isNullOrBlank() -> "missing_command_id"
        commandDeviceId.isBlank() -> "missing_device_id"
        commandDeviceId != deviceId -> "command_not_for_device"
        kind.isBlank() -> "missing_command_kind"
        kind !in REMOTE_UNENROLL_KINDS -> "unsupported_unenroll_kind"
        expiresAt.isBlank() -> "missing_expires_at"
        expiry == null -> "invalid_expires_at"
        !expiry.isAfter(Instant.ofEpochSecond(nowEpochSeconds)) -> "authorization_expired"
        else -> null
    }
}

/**
 * The signed part of a command: the version it claims, the fields it has, and what it names.
 *
 * A v2 authorization without its signed bytes is not a v2 authorization — the tag and the
 * envelope are the whole difference, so verifying the canonical object instead would check
 * nothing that says "offboarding".
 */
private fun authorizationRefusal(
    command: JsonObject,
    binding: RemoteAuthorizationBinding,
): String? {
    val document = command.authorizationDocument() ?: return "missing_signed_authorization"
    val version = envelopeVersionOf(document) ?: return "unknown_envelope_version"
    if (version == PolicyEnvelopeVersion.V2 && document.text("signed_payload").isNullOrBlank()) {
        return "missing_signed_payload"
    }
    val canonical = document.text("canonical")
    val signature = document.text("signature")
    val expectedSha = document.text("sha256")
    if (canonical.isNullOrBlank() || signature.isNullOrBlank() || expectedSha.isNullOrBlank()) {
        return "missing_signed_authorization"
    }
    return if (canonicalBinds(canonical, version, command, binding)) null else "authorization_not_bound"
}

/**
 * Whether the canonical object names this command, this phone, this policy and this family.
 *
 * A list rather than a chain of `&&`, so each binding is a line a reader can check and a
 * missing field answers the same way a wrong one does.
 */
private fun canonicalBinds(
    canonical: String,
    version: Int,
    command: JsonObject,
    binding: RemoteAuthorizationBinding,
): Boolean {
    val signed = runCatching { Json.parseToJsonElement(canonical).jsonObject }.getOrNull() ?: return false
    val matches =
        listOf(
            signed.text("command_id") to command.text("command_id"),
            signed.text("kind") to command.text("kind"),
            signed.text("expires_at") to command.text("expires_at"),
            signed.text("device_id") to binding.deviceId,
            signed.text("device_key_fingerprint") to binding.deviceKeyFingerprint,
            signed.text("policy_key_id") to binding.policyKeyId,
        ).all { (signedValue, row) -> signedValue == row }
    val revision = signed["policy_revision"]?.jsonPrimitive?.intOrNull == binding.policyRevision
    // v2 names the family as well. The server checks it too; the phone is the enforcement
    // point, so it checks it here.
    val family = version == PolicyEnvelopeVersion.V1 || signed.text("family_id") == binding.familyId
    return matches && revision && family
}

/** Whether the signed bytes verify against the pinned policy key for the version they claim. */
private fun authorizationVerifies(
    document: JsonObject,
    stored: StoredPolicy,
    binding: RemoteAuthorizationBinding,
): Boolean {
    val canonical = document.text("canonical") ?: return false
    val signature = document.text("signature") ?: return false
    val expectedSha = document.text("sha256") ?: return false
    if (document.text("key_id") != stored.keyId) return false
    return when (envelopeVersionOf(document)) {
        PolicyEnvelopeVersion.V1 -> verifiesCanonical(canonical, signature, expectedSha, stored)
        PolicyEnvelopeVersion.V2 -> verifiesEnvelope(document, signature, expectedSha, stored, binding)
        else -> false
    }
}

/** A v1 signature covers the canonical object itself. */
private fun verifiesCanonical(
    canonical: String,
    signature: String,
    expectedSha: String,
    stored: StoredPolicy,
): Boolean {
    val check =
        PolicyEnvelopeCheck.verify(
            stored.signingKeyPem,
            canonical.toByteArray(),
            signature,
            expectedSha,
            ::sha256Hex,
        )
    return check is PolicyEnvelopeCheck.Result.Valid
}

/** A v2 signature covers the tag plus the envelope, and the queued hash is of those bytes. */
private fun verifiesEnvelope(
    document: JsonObject,
    signature: String,
    expectedSha: String,
    stored: StoredPolicy,
    binding: RemoteAuthorizationBinding,
): Boolean {
    val signedPayload = document.text("signed_payload") ?: return false
    val parsed =
        PolicyEnvelopeV2.parseUnenroll(signedPayload) as? PolicyEnvelopeV2.ParsedUnenroll.Authorization
            ?: return false
    // The hash the server queued is the hash of the bytes it signed, so a payload swapped
    // after the queue RPC checked it fails here.
    if (!sha256Hex(parsed.signedBytes).equals(expectedSha, ignoreCase = true)) return false
    val envelope = parsed.envelope
    if (envelope.familyId != binding.familyId || envelope.policyKeyId != stored.keyId) return false
    return PolicyEnvelopeCheck.checkSignature(stored.signingKeyPem, parsed.signedBytes, signature) == null
}

/** One SHA-256, lowercase hex — the form the server stores and the envelope compares. */
private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}
