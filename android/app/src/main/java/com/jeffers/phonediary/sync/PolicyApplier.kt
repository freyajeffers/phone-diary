package com.jeffers.phonediary.sync

import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerPolicyController
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyAcceptance
import com.jeffers.phonediary.data.PolicyApi
import com.jeffers.phonediary.data.PolicyBinding
import com.jeffers.phonediary.data.PolicyDelivery
import com.jeffers.phonediary.data.PolicyStore
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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
        if (stored != null && revision <= stored.revision) return Outcome.UpToDate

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

        // R10-05. The server dual-emits: a v1 row carries neither field, and an older build
        // reads the same three values it always did. A v2 row names the bytes the signature
        // actually covers, which is the tag and the envelope rather than the body.
        val envelopeVersion =
            fetched["envelope_version"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toIntOrNull()
                ?: PolicyAcceptance.ENVELOPE_V1
        val signedPayload = fetched["signed_payload"]?.jsonPrimitive?.contentOrNull

        if (canonical == null || expectedSha == null || keyId == null || signingKey == null || signature == null) {
            api.ackPolicy(revision, "rejected", INCOMPLETE_ENVELOPE)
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
                        ),
                    store = store,
                    harden = harden,
                    binding = binding,
                )
        ) {
            is PolicyAcceptance.Outcome.Applied -> {
                context?.let { deviceContext ->
                    runCatching {
                        com.jeffers.phonediary.admin.DeviceOwnerScheduleCoordinator
                            .refresh(deviceContext)
                    }
                    // A place added or removed in the portal must arm or disarm its circle
                    // now, not the next time somebody opens the app.
                    runCatching {
                        com.jeffers.phonediary.location.CoarseGeofenceProfileController
                            .reconcile(deviceContext)
                    }
                    // The signed policy is where a parent's approval arrives, so this is the
                    // moment an app stops waiting. It runs even when the coordinator above
                    // failed: a schedule problem must not keep a child out of an app the
                    // parent has just allowed.
                    runCatching {
                        com.jeffers.phonediary.apps.QuarantineController
                            .reconcile(deviceContext)
                    }
                    // The child is told what changed, once, in sentences that name a time
                    // or an app rather than a field. A notice is a courtesy: a phone that
                    // cannot post must still have applied and acknowledged the policy.
                    runCatching {
                        com.jeffers.phonediary.notifications.ParentUpdateNotifier.rulesChanged(
                            deviceContext,
                            com.jeffers.phonediary.notifications.PolicyChangeSummary.describe(
                                previousBody = stored?.body,
                                nextBody = canonical,
                                labelOf = { packageName -> appLabel(deviceContext, packageName) },
                            ),
                        )
                    }
                }
                api.ackPolicy(revision, "applied", null)
                Outcome.Applied(outcome.revision)
            }

            is PolicyAcceptance.Outcome.Refused -> {
                api.ackPolicy(revision, "rejected", outcome.reason)
                Outcome.Rejected(revision, outcome.reason)
            }

            PolicyAcceptance.Outcome.Current -> Outcome.UpToDate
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
}
