package com.jeffers.phonediary.sync

import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerPolicyController
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.StoredPolicy
import com.jeffers.phonediary.security.PolicyEnvelopeCheck
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest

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

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    internal fun requiredCategories(s: String): Set<String> = PolicyStore.requiredCategoriesFromBody(s)

    /**
     * Fetches the current revision, verifies it, and acknowledges the result.
     *
     * The acknowledgement is sent either way: a device that refuses a policy
     * must say so, otherwise the portal shows "published" for something the
     * phone never accepted.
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

        if (canonical == null || expectedSha == null || keyId == null || signingKey == null || signature == null) {
            api.ackPolicy(revision, "rejected", "incomplete_envelope")
            return Outcome.Rejected(revision, "incomplete_envelope")
        }

        // Pinning: the first policy this device sees establishes the key. A later
        // policy claiming a different key is refused rather than trusted,
        // however valid its signature looks.
        if (stored != null && stored.keyId != keyId) {
            api.ackPolicy(revision, "rejected", "key_changed")
            return Outcome.Rejected(revision, "key_changed")
        }

        return when (
            val check =
                PolicyEnvelopeCheck.verify(
                    publicKeyPem = signingKey,
                    canonical = canonical.toByteArray(),
                    signatureBase64 = signature,
                    expectedSha256Hex = expectedSha,
                    sha256 = ::sha256Hex,
                )
        ) {
            is PolicyEnvelopeCheck.Result.Valid -> {
                val managementOutcome =
                    hardener?.invoke(
                        ManagedDevicePolicy.fromBody(canonical),
                        requiredCategories(canonical),
                    ) ?: context?.let { deviceContext ->
                        com.jeffers.phonediary.admin.DeviceOwnerGuard.harden(
                            deviceContext,
                            ManagedDevicePolicy.fromBody(canonical),
                            requiredCategories(canonical),
                        )
                    }
                when (managementOutcome) {
                    is DeviceOwnerPolicyController.Outcome.Failed -> {
                        // A stable code the portal can translate into a sentence, with
                        // the platform's own detail after it for the log and for anyone
                        // reading the acknowledgement row. A bare exception message in
                        // `reason_code` is an identifier no parent can act on.
                        val reason = "hardening_failed: ${managementOutcome.reason}"
                        api.ackPolicy(revision, "rejected", reason)
                        Outcome.Rejected(revision, reason)
                    }

                    DeviceOwnerPolicyController.Outcome.NotOwner,
                    is DeviceOwnerPolicyController.Outcome.Applied,
                    null,
                    -> {
                        store.save(
                            StoredPolicy(
                                revision = revision,
                                keyId = keyId,
                                signingKeyPem = signingKey,
                                canonical = canonical,
                                body = canonical,
                                appliedAtEpochMillis = System.currentTimeMillis(),
                            ),
                        )
                        context?.let { deviceContext ->
                            runCatching {
                                com.jeffers.phonediary.admin.DeviceOwnerScheduleCoordinator
                                    .refresh(deviceContext)
                            }
                        }
                        api.ackPolicy(revision, "applied", null)
                        Outcome.Applied(revision)
                    }
                }
            }

            is PolicyEnvelopeCheck.Result.Invalid -> {
                api.ackPolicy(revision, "rejected", check.reason)
                Outcome.Rejected(revision, check.reason)
            }
        }
    }
}
