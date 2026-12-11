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
 *     the phone could re-key it — and the key the signature is checked against is the pin,
 *     never the PEM that travelled with the delivery (see [PinnedSigningKeys]);
 *  3. a signature or a hash that does not verify is refused.
 *
 * Device-owner hardening is the caller's business (it needs a `Context`, and the caller
 * already owns it), so it is a callback that returns a stable failure reason, or null.
 */
object PolicyAcceptance {
    /** The build pins keys, and this delivery's key id is not one of them. */
    const val KEY_NOT_PINNED: String = "key_not_pinned"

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

        // Pinning, and the same rule the id comparison always claimed to be: a later policy
        // claiming a different key is refused rather than trusted.
        if (stored != null && stored.keyId != delivery.keyId) {
            return Outcome.Refused(delivery.revision, "key_changed")
        }

        // Where the verification key comes from, in order, and never from the delivery's own
        // PEM for a key id this phone already holds:
        //
        //  1. the compile-time pin — exclusive when this build carries one, so a key the
        //     server minted after the APK was signed is refused even under a familiar id;
        //  2. the key this phone already accepted under this id — the shipped model;
        //  3. the delivery's own PEM, only for the *first* policy on a build with no pin.
        //     That is trust-on-first-use, it is what a developer build has, and it is the
        //     only case where the PEM in a delivery is believed.
        val pinned = PinnedSigningKeys.publicKeyPem(delivery.keyId)
        if (pinned == null && PinnedSigningKeys.pinned()) {
            return Outcome.Refused(delivery.revision, KEY_NOT_PINNED)
        }
        val verifierPem = pinned ?: stored?.signingKeyPem ?: delivery.signingKeyPem

        val check =
            PolicyEnvelopeCheck.verify(
                publicKeyPem = verifierPem,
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

        store.save(
            StoredPolicy(
                revision = delivery.revision,
                keyId = delivery.keyId,
                // The key that actually verified, so a later policy is held to the same one
                // even when the build carries no pin of its own.
                signingKeyPem = verifierPem,
                canonical = delivery.canonical,
                body = delivery.canonical,
                appliedAtEpochMillis = System.currentTimeMillis(),
            ),
        )
        return Outcome.Applied(delivery.revision)
    }
}
