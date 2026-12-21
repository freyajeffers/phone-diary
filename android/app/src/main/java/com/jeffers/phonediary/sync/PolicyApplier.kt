package com.jeffers.phonediary.sync

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.admin.DeviceOwnerPolicyController
import com.jeffers.phonediary.admin.GraduationDisclosure
import com.jeffers.phonediary.admin.GraduationGate
import com.jeffers.phonediary.data.CustodyJson
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyAcceptance
import com.jeffers.phonediary.data.PolicyApi
import com.jeffers.phonediary.data.PolicyBinding
import com.jeffers.phonediary.data.PolicyDelivery
import com.jeffers.phonediary.data.PolicyStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun ackPolicy(
    api: PolicyApi,
    revision: Int,
    state: String,
    reason: String?,
) {
    runCatching { api.ackPolicy(revision, state, reason) }
        .onFailure { Log.w("PD_POLICY", "policy acknowledgement failed: $revision", it) }
}

object PolicyApplier {
    sealed interface Outcome {
        data class Applied(
            val revision: Int,
        ) : Outcome

        data class Rejected(
            val revision: Int,
            val reason: String,
        ) : Outcome

        data object UpToDate : Outcome

        data object NoPolicy : Outcome
    }

    internal fun requiredCategories(s: String): Set<String> = PolicyStore.requiredCategoriesFromBody(s)

    /**
     * Fetches the current revision, verifies it, and acknowledges the result.
     *
     * The acknowledgement is sent either way: a device that refuses a policy
     * must say so, otherwise the portal shows "published" for something the
     * phone never accepted.
     *
     * The decision itself lives in [PolicyAcceptance], which the sneakernet bundle path
     * also uses. A policy read from a file and a policy read over HTTPS are held to the
     * same revision, pinning and signature rules, so the offline path cannot become the
     * weaker one.
     */
    fun apply(
        api: PolicyApi,
        store: PolicyStore,
        context: Context? = null,
        hardener: ((ManagedDevicePolicy, Set<String>) -> DeviceOwnerPolicyController.Outcome)? = null,
    ): Outcome {
        val fetched = api.fetchPolicy()
        val revision = fetched["revision"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        if (revision == 0) return Outcome.NoPolicy

        // A revision this device already holds needs no envelope: there is nothing to
        // apply, and asking the server to re-send a signature for it is a round trip for
        // an answer the phone already has.
        val stored = store.load()
        if (stored != null && revision <= stored.revision) {
            // A previous apply may have committed locally while this acknowledgement failed.
            // Re-acknowledge the equal revision without reapplying the policy.
            if (revision == stored.revision) ackPolicy(api, revision, "applied", null)
            return Outcome.UpToDate
        }

        val canonical = fetched["canonical"]?.jsonPrimitive?.contentOrNull
        val expectedSha = fetched["sha256"]?.jsonPrimitive?.contentOrNull
        val keyId = fetched["key_id"]?.jsonPrimitive?.contentOrNull
        val signingKey = fetched["signing_key"]?.jsonPrimitive?.contentOrNull
        val signature =
            fetched["envelope"]
                ?.jsonObject
                ?.get("signature")
                ?.jsonPrimitive
                ?.contentOrNull

        // Wave S0-2B. The signing function emits v2 only, so a fetch without a v2 envelope is a
        // deployment mismatch: older builds dual-accepted, and a v1 row would now be applied
        // against a verifier that no longer produces v1 signatures. Reading the missing field as
        // v1 is what makes the refusal say so (`envelope_v1_retired`) instead of inventing a
        // third answer.
        val envelopeVersion =
            fetched["envelope_version"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toIntOrNull()
                ?: PolicyAcceptance.ENVELOPE_V1
        val signedPayload = fetched["signed_payload"]?.jsonPrimitive?.contentOrNull
        // W12-02C: the other parent's signature, verified here against the key pinned on this
        // phone — never against a PEM the delivery brought with it.
        val parentCosignature =
            CustodyJson.cosignature(fetched["parent_cosignature"] as? JsonObject)

        if (canonical == null || expectedSha == null || keyId == null || signingKey == null || signature == null) {
            ackPolicy(api, revision, "rejected", INCOMPLETE_ENVELOPE)
            return Outcome.Rejected(revision, INCOMPLETE_ENVELOPE)
        }

        // The v2 envelope names the device and the family it is for. Without this the phone
        // could only check that *a* device's policy was signed, which is what v1 already did.
        val binding =
            context?.let { deviceContext ->
                DeviceStore(deviceContext).load()?.let { enrollment ->
                    PolicyBinding(deviceId = enrollment.deviceId, familyId = enrollment.familyId)
                }
            }

        val harden: ((ManagedDevicePolicy, Set<String>) -> String?)? =
            when {
                hardener != null -> { policy, categories -> hardener(policy, categories).failureReason() }
                context != null -> { policy, categories ->
                    com.jeffers.phonediary.admin.DeviceOwnerGuard
                        .harden(context, policy, categories)
                        .failureReason()
                }
                else -> null
            }

        return when (
            val outcome =
                PolicyAcceptance.apply(
                    delivery =
                        PolicyDelivery(
                            revision = revision,
                            canonical = canonical,
                            sha256 = expectedSha,
                            keyId = keyId,
                            signingKeyPem = signingKey,
                            signature = signature,
                            envelopeVersion = envelopeVersion,
                            signedPayloadBase64 = signedPayload,
                            parentCosignature = parentCosignature,
                        ),
                    store = store,
                    harden = harden,
                    binding = binding,
                )
        ) {
            is PolicyAcceptance.Outcome.Applied -> {
                // R10-ADV8-05. The graduation date is bound here, from the first policy this
                // phone verifies, and every later attempt to move it is recorded rather than
                // obeyed. It is a lifecycle act, not a policy field, so it runs before anything
                // reads the new body.
                context?.let { GraduationGate.reconcile(it, GraduationDisclosure.fromPolicyBody(canonical)) }
                context?.let { deviceContext ->
                    val required = PolicyStore.requiredCategoriesFromBody(canonical)
                    com.jeffers.phonediary.consent.ConsentEscalation.refresh(
                        deviceContext,
                        required,
                        required.filterTo(mutableSetOf()) {
                            com.jeffers.phonediary.consent
                                .ConsentPreferences(deviceContext)
                                .categoryOptedIn(it)
                        },
                    )
                }
                runPostApplyActions(context, stored?.body, canonical)
                context?.let { deviceContext ->
                    runCatching {
                        com.jeffers.phonediary.data.CaptureLog
                            .forContext(deviceContext)
                            .record("POLICY_CHANGED", "collection rules updated")
                    }
                }
                ackPolicy(api, revision, "applied", null)
                Outcome.Applied(outcome.revision)
            }

            is PolicyAcceptance.Outcome.Refused -> {
                // A latched household's refusal is a custody event, not a bad signature: the
                // child's own receipt should say the second signature was missing or wrong.
                if (outcome.reason in CUSTODY_REFUSALS) recordCosignRefusal(context)
                ackPolicy(api, revision, "rejected", outcome.reason)
                Outcome.Rejected(revision, outcome.reason)
            }

            PolicyAcceptance.Outcome.Current -> Outcome.UpToDate
        }
    }

    private fun recordCosignRefusal(context: Context?) {
        context ?: return
        runCatching {
            com.jeffers.phonediary.data.CaptureLog
                .forContext(context)
                .record("POLICY_COSIGN_REJECTED", "a policy without a verifiable parent co-signature")
        }
    }

    private fun runPostApplyActions(
        context: Context?,
        previousBody: String?,
        nextBody: String,
    ) {
        context?.let { deviceContext ->
            runCatching {
                com.jeffers.phonediary.admin.DeviceOwnerScheduleCoordinator
                    .refresh(deviceContext)
            }
            // A place added or removed in the portal must arm or disarm its circle immediately.
            runCatching {
                com.jeffers.phonediary.location.CoarseGeofenceProfileController
                    .reconcile(deviceContext)
            }
            // A schedule failure must not keep a newly allowed app quarantined.
            runCatching {
                com.jeffers.phonediary.apps.QuarantineController
                    .reconcile(deviceContext)
            }
            // Notifications are a courtesy; policy application remains authoritative.
            runCatching {
                com.jeffers.phonediary.notifications.ParentUpdateNotifier.rulesChanged(
                    deviceContext,
                    com.jeffers.phonediary.notifications.PolicyChangeSummary.describe(
                        previousBody = previousBody,
                        nextBody = nextBody,
                        labelOf = { packageName -> appLabel(deviceContext, packageName) },
                    ),
                )
            }
        }
    }

    /** The app name a child would use, falling back to the package when it is gone. */
    private fun appLabel(
        context: android.content.Context,
        packageName: String,
    ): String =
        runCatching {
            val manager = context.packageManager
            manager.getApplicationLabel(manager.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault(packageName)

    /** The stable code a hardening failure carries, or null when hardening let it through. */
    private fun DeviceOwnerPolicyController.Outcome.failureReason(): String? {
        val failed = this as? DeviceOwnerPolicyController.Outcome.Failed
        return failed?.reason
    }

    /** The one refusal the network path can produce before it has an envelope to check. */
    private const val INCOMPLETE_ENVELOPE = "incomplete_envelope"

    /** The reasons that mean "split custody said no", not "the server's signature is bad". */
    private val CUSTODY_REFUSALS: Set<String> =
        setOf(
            PolicyAcceptance.PARENT_COSIGNATURE_REFUSED,
            PolicyAcceptance.CUSTODY_UNLATCH_REFUSED,
            com.jeffers.phonediary.data.CustodyJson.KEYS_INVALID,
            com.jeffers.phonediary.data.CustodyJson.KEYS_MISSING,
            com.jeffers.phonediary.data.CustodyJson.INVALID_BLOCK,
            com.jeffers.phonediary.data.SplitCustodyStore.KEYS_INVALID,
            com.jeffers.phonediary.data.SplitCustodyStore.STORE_UNAVAILABLE,
        )
}
