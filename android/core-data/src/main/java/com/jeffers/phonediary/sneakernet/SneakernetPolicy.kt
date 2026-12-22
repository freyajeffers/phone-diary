package com.jeffers.phonediary.sneakernet

import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyAcceptance
import com.jeffers.phonediary.data.PolicyBinding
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

    /** The bundle names another phone: a sibling's policy is not this phone's policy. */
    const val OTHER_DEVICE: String = "other_device"

    /** The bundle names neither, and this phone is enrolled — so the file proves nothing. */
    const val NO_IDENTITY: String = "no_identity"

    /**
     * @param expectedFamilyId the family this phone belongs to; a bundle naming another
     *   one is refused rather than applied, because a limit written for a different child
     *   is not a limit this phone should enforce.
     * @param expectedDeviceId this phone's own id. A bundle written for a sibling carries the
     *   same family and a valid signature, so the family check alone cannot tell them apart:
     *   swapping the file between two phones in one family handed one child the other's
     *   limits (R12-A2-05).
     * @param harden device-owner hardening, which the caller supplies because it needs a
     *   `Context`; a failure reason is a refusal.
     *
     * Both ids are checked, and the pair is also what a v2 envelope is bound to: a bundle
     * whose envelope names another device or family is refused by [PolicyAcceptance] even
     * when the header's ids were rewritten to match, because the envelope is signed and the
     * header is not. When either id is unknown (a phone that is not enrolled) there is no
     * binding to check, and the signature is held to the pin alone.
     */
    fun install(
        payload: SneakernetBundle.PolicyPayload,
        store: PolicyStore,
        expectedFamilyId: String? = null,
        bundleFamilyId: String? = null,
        expectedDeviceId: String? = null,
        bundleDeviceId: String? = null,
        harden: ((ManagedDevicePolicy, Set<String>) -> String?)? = null,
    ): Outcome {
        // An enrolled phone knows who it is, so a bundle that will not say is a bundle that
        // cannot be checked. The check used to be skipped whenever either side was null, which
        // meant a file with no ids at all was accepted by every phone.
        if (expectedFamilyId != null && bundleFamilyId.isNullOrBlank()) return Outcome.Refused(NO_IDENTITY)
        if (expectedDeviceId != null && bundleDeviceId.isNullOrBlank()) return Outcome.Refused(NO_IDENTITY)
        if (expectedFamilyId != null && bundleFamilyId != expectedFamilyId) {
            return Outcome.Refused(OTHER_FAMILY)
        }
        if (expectedDeviceId != null && bundleDeviceId != expectedDeviceId) {
            return Outcome.Refused(OTHER_DEVICE)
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
                        envelopeVersion = payload.envelopeVersion,
                        signedPayloadBase64 = payload.signedPayload,
                    ),
                store = store,
                harden = harden,
                // The binding the identity checks above already compared: a v2 envelope names
                // the device and family it was signed for, and without this the offline path
                // refused every v2 bundle as `envelope_unbound` while the network path checked
                // it. Passing it is what makes the file path the same decision, not a weaker
                // one (R12-A2-05).
                binding =
                    if (expectedDeviceId != null && expectedFamilyId != null) {
                        PolicyBinding(deviceId = expectedDeviceId, familyId = expectedFamilyId)
                    } else {
                        null
                    },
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
