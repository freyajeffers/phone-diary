package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.PolicyEnvelopeCheck
import java.security.MessageDigest

/**
 * The six fields a signed policy arrives as, however it arrived.
 *
 * `rpc_fetch_policy_v1` returns exactly these, and so does a sneakernet bundle. Keeping
 * one shape is what lets the network path and the file path share one decision: a policy
 * verified from a USB stick is not more trustworthy than one verified over HTTPS, and the
 * checks must not drift apart until one of them is weaker than the other.
 */
data class PolicyDelivery(
    val revision: Int,
    val canonical: String,
    val sha256: String,
    val keyId: String,
    val signingKeyPem: String,
    val signature: String,
)

/**
 * Whether a delivered policy may replace the one in force — and if not, why.
 *
 * The three refusals that matter are all here, in this order:
 *
 *  1. a revision at or below the stored one is not an update, it is a replay;
 *  2. a policy signed by a *different* key than the one this device pinned is refused
 *     however valid its signature looks, because otherwise the first attacker to reach
 *     the phone could re-key it;
 *  3. a signature or a hash that does not verify is refused.
 *
 * Device-owner hardening is the caller's business (it needs a `Context`, and the caller
 * already owns it), so it is a callback that returns a stable failure reason, or null.
 */
object PolicyAcceptance {
    sealed interface Outcome {
        data class Applied(
            val revision: Int,
        ) : Outcome

        data class Refused(
            val revision: Int,
            val reason: String,
        ) : Outcome

        /** The stored policy is already at or past this revision. */
        data object Current : Outcome
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun apply(
        delivery: PolicyDelivery,
        store: PolicyStore,
        harden: ((ManagedDevicePolicy, Set<String>) -> String?)? = null,
    ): Outcome {
        val stored = store.load()
        if (stored != null && delivery.revision <= stored.revision) return Outcome.Current

        // Pinning: the first policy this device sees establishes the key. A later policy
        // claiming a different key is refused rather than trusted.
        if (stored != null && stored.keyId != delivery.keyId) {
            return Outcome.Refused(delivery.revision, "key_changed")
        }

        val check =
            PolicyEnvelopeCheck.verify(
                publicKeyPem = delivery.signingKeyPem,
                canonical = delivery.canonical.toByteArray(),
                signatureBase64 = delivery.signature,
                expectedSha256Hex = delivery.sha256,
                sha256 = ::sha256Hex,
            )
        if (check is PolicyEnvelopeCheck.Result.Invalid) {
            return Outcome.Refused(delivery.revision, check.reason)
        }

        val categories = PolicyStore.requiredCategoriesFromBody(delivery.canonical)
        val hardeningFailure = harden?.invoke(ManagedDevicePolicy.fromBody(delivery.canonical), categories)
        if (hardeningFailure != null) {
            // A stable code the portal can translate into a sentence, with the platform's
            // own detail after it for the log and for anyone reading the acknowledgement.
            return Outcome.Refused(delivery.revision, "hardening_failed: $hardeningFailure")
        }

        stored?.let(store::snapshotLastKnownGood)
        store.save(
            StoredPolicy(
                revision = delivery.revision,
                keyId = delivery.keyId,
                signingKeyPem = delivery.signingKeyPem,
                canonical = delivery.canonical,
                body = delivery.canonical,
                appliedAtEpochMillis = System.currentTimeMillis(),
            ),
        )
        return Outcome.Applied(delivery.revision)
    }
}
