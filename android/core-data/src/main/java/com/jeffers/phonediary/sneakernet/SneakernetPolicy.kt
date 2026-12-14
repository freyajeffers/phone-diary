package com.jeffers.phonediary.sneakernet

import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyAcceptance
import com.jeffers.phonediary.data.PolicyDelivery
import com.jeffers.phonediary.data.PolicyStore

/**
 * Applying a policy that arrived as a file.
 *
 * The whole point of the offline path is a phone that cannot reach the server, so it must
 * not become a phone that trusts anything handed to it. A bundle's policy is verified
 * exactly as far as the network path verifies one — hash, signature, pinned key, monotonic
 * revision — and refuses the same ways ([PolicyAcceptance] is the one implementation).
 *
 * One thing a file cannot do is acknowledge itself. The parent's portal shows "published"
 * and "applied" as separate facts, and an offline import leaves the second one unproven
 * until the phone next reaches the network. That is honest: the phone applies the policy,
 * because the signature is the authority, and the acknowledgement follows on the next
 * check-in. Nothing here pretends otherwise.
 */
object SneakernetPolicy {
    sealed interface Outcome {
        data class Applied(
            val revision: Int,
        ) : Outcome

        data class Refused(
            val reason: String,
        ) : Outcome

        /** This phone already holds this revision or a newer one. */
        data object Current : Outcome
    }

    /** Why a bundle was refused before any signature was looked at. */
    const val OTHER_FAMILY: String = "other_family"

    /**
     * @param expectedFamilyId the family this phone belongs to; a bundle naming another
     *   one is refused rather than applied, because a limit written for a different child
     *   is not a limit this phone should enforce.
     * @param harden device-owner hardening, which the caller supplies because it needs a
     *   `Context`; a failure reason is a refusal.
     */
    fun install(
        payload: SneakernetBundle.PolicyPayload,
        store: PolicyStore,
        expectedFamilyId: String? = null,
        bundleFamilyId: String? = null,
        harden: ((ManagedDevicePolicy, Set<String>) -> String?)? = null,
    ): Outcome {
        if (expectedFamilyId != null && bundleFamilyId != null && expectedFamilyId != bundleFamilyId) {
            return Outcome.Refused(OTHER_FAMILY)
        }

        val outcome =
            PolicyAcceptance.apply(
                delivery =
                    PolicyDelivery(
                        revision = payload.revision,
                        canonical = payload.canonical,
                        sha256 = payload.sha256,
                        keyId = payload.keyId,
                        signingKeyPem = payload.signingKey,
                        signature = payload.signature,
                    ),
                store = store,
                harden = harden,
                // A bundle written before the Wave S0-2B cutover still carries a v1 signature,
                // and it is checked against the same pinned key, body hash and revision order as
                // a network policy — so the offline path is the one caller allowed to verify it.
                envelopePolicy = PolicyAcceptance.EnvelopePolicy.ALLOW_RETIRED_V1,
            )

        return when (outcome) {
            is PolicyAcceptance.Outcome.Applied -> Outcome.Applied(outcome.revision)
            is PolicyAcceptance.Outcome.Refused -> Outcome.Refused(outcome.reason)
            PolicyAcceptance.Outcome.Current -> Outcome.Current
        }
    }
}
