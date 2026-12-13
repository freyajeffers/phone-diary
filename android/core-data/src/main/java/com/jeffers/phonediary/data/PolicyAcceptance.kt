package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.PolicyEnvelope
import com.jeffers.phonediary.security.PolicyEnvelopeCheck
import java.security.MessageDigest
import java.util.Base64

/**
 * The fields a signed policy arrives as, however it arrived.
 *
 * `rpc_fetch_policy_v1` returns these, and so does a sneakernet bundle. Keeping one shape is
 * what lets the network path and the file path share one decision: a policy verified from a USB
 * stick is not more trustworthy than one verified over HTTPS, and the checks must not drift
 * apart until one of them is weaker than the other.
 *
 * Two of them describe the *envelope* rather than the policy (R10-05): [envelopeVersion] and,
 * for version 2, [signedPayloadBase64] — the exact tagged bytes the signature covers. A v1
 * delivery leaves both at their defaults, so every caller that predates v2 reads the same
 * fields it always did.
 */
data class PolicyDelivery(
    val revision: Int,
    val canonical: String,
    val sha256: String,
    val keyId: String,
    val signingKeyPem: String,
    val signature: String,
    /** 1: the body text is signed. 2: `tag + canonical envelope` is signed. */
    val envelopeVersion: Int = PolicyAcceptance.ENVELOPE_V1,
    /** v2 only. Base64 of the tagged bytes; null is a refusal, never a fallback to v1. */
    val signedPayloadBase64: String? = null,
)

/**
 * What this phone is, for the parts of a v2 envelope that name it.
 *
 * The envelope binds a policy to one device and one family. Without these the phone can only
 * check that *some* device's policy was signed, which is what v1 already did.
 */
data class PolicyBinding(
    val deviceId: String,
    val familyId: String,
)

/**
 * Whether a delivered policy may replace the one in force — and if not, why.
 *
 * The refusals that matter, in this order:
 *
 *  1. a revision at or below the stored one is not an update, it is a replay;
 *  2. a policy signed by a *different* key than the one this device pinned is refused however
 *     valid its signature looks, because otherwise the first attacker to reach the phone could
 *     re-key it — and the key the signature is checked against is the pin, never the PEM that
 *     travelled with the delivery (see [PinnedSigningKeys]);
 *  3. a v1 envelope is refused by the network path outright after the Wave S0-2B cutover
 *     ([EnvelopePolicy.V2_ONLY]): the signing function no longer emits v1, so a v1 row is a
 *     deployment mismatch, not a policy. A sneakernet bundle written before the cutover is
 *     still a bundle this phone can verify, so that path opts into
 *     [EnvelopePolicy.ALLOW_RETIRED_V1] explicitly — and a family that has latched split
 *     custody refuses v1 on *that* path too ([CustodyLatch]): v1's bytes name no family, so
 *     a latched family cannot tell a policy its parents co-signed from one the server
 *     invented;
 *  4. a v2 envelope has to be the canonical bytes it claims to be, bound to this device, this
 *     family, this revision, this body and this key, and only then is its signature checked;
 *  5. a signature or a hash that does not verify is refused.
 *
 * Device-owner hardening is the caller's business (it needs a `Context`, and the caller already
 * owns it), so it is a callback that returns a stable failure reason, or null.
 */
object PolicyAcceptance {
    /** The build pins keys, and this delivery's key id is not one of them. */
    const val KEY_NOT_PINNED: String = "key_not_pinned"

    /** A v1 signature, which no network path accepts after Wave S0-2B. */
    const val ENVELOPE_V1_RETIRED: String = "envelope_v1_retired"

    const val ENVELOPE_V1: Int = 1
    const val ENVELOPE_V2: Int = 2

    /**
     * Which callers may still verify a v1 policy after the fleet retired it.
     *
     * The default is [V2_ONLY] because the safe default is the one a new caller gets without
     * thinking about it: the signing function emits v2 only, so a v1 row fetched over HTTPS is
     * a deployment mismatch rather than a policy. A sneakernet bundle written before the
     * cutover is still verifiable — same pinned key, same body hash, same revision ordering —
     * so the offline path asks for [ALLOW_RETIRED_V1] by name, and the exception is visible at
     * the one call site that needs it.
     */
    enum class EnvelopePolicy {
        V2_ONLY,
        ALLOW_RETIRED_V1,
    }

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
        binding: PolicyBinding? = null,
        envelopePolicy: EnvelopePolicy = EnvelopePolicy.V2_ONLY,
    ): Outcome {
        val stored = store.load()
        if (stored != null && delivery.revision <= stored.revision) return Outcome.Current

        // Wave S0-2B. The signing function emits v2 only, so a v1 delivery over the network is
        // a mismatch, not an older policy: applying it would look like success while the child's
        // limits never moved. Only the offline bundle path may still hand one over.
        if (delivery.envelopeVersion == ENVELOPE_V1 && envelopePolicy == EnvelopePolicy.V2_ONLY) {
            return Outcome.Refused(delivery.revision, ENVELOPE_V1_RETIRED)
        }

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

        val envelopeFailure = verifyEnvelope(delivery, verifierPem, binding)
        if (envelopeFailure != null) {
            return Outcome.Refused(delivery.revision, envelopeFailure)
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

    /** @return a stable refusal reason, or null when the envelope verifies. */
    private fun verifyEnvelope(
        delivery: PolicyDelivery,
        verifierPem: String,
        binding: PolicyBinding?,
    ): String? =
        when (delivery.envelopeVersion) {
            ENVELOPE_V1 -> verifyVersion1(delivery, verifierPem)
            ENVELOPE_V2 -> verifyVersion2(delivery, verifierPem, binding)
            else -> "envelope_version_unknown"
        }

    private fun verifyVersion1(
        delivery: PolicyDelivery,
        verifierPem: String,
    ): String? {
        if (CustodyLatch.latched()) return ENVELOPE_V1_RETIRED
        val check =
            PolicyEnvelopeCheck.verify(
                publicKeyPem = verifierPem,
                canonical = delivery.canonical.toByteArray(),
                signatureBase64 = delivery.signature,
                expectedSha256Hex = delivery.sha256,
                sha256 = ::sha256Hex,
            )
        return (check as? PolicyEnvelopeCheck.Result.Invalid)?.reason
    }

    /**
     * v2, in the order the guarantees depend on.
     *
     * The body hash first, because the body is what gets applied; then the signed bytes, because
     * they are what the signature covers; then the bindings, because they are what makes the
     * signature apply to *this* phone; and the signature last, so a malformed envelope is
     * refused without spending an asymmetric verification on it.
     */
    @Suppress("ReturnCount") // one named refusal per binding, so an acknowledgement says which
    private fun verifyVersion2(
        delivery: PolicyDelivery,
        verifierPem: String,
        binding: PolicyBinding?,
    ): String? {
        // The hash the server reported is over the body it sent as `canonical`.
        if (!sha256Hex(delivery.canonical.toByteArray()).equals(delivery.sha256, ignoreCase = true)) {
            return "hash_mismatch"
        }
        val signedPayload = delivery.signedPayloadBase64 ?: return "signed_payload_missing"
        val parsed =
            when (val result = PolicyEnvelopeV2.parsePolicy(signedPayload)) {
                is PolicyEnvelopeV2.Parsed.Policy -> result
                is PolicyEnvelopeV2.Parsed.Invalid -> return result.reason
            }
        val envelope = parsed.envelope

        // One deliverable fact per refusal, so the acknowledgement says which binding failed
        // rather than "invalid".
        if (envelope.bodySha256.lowercase() != delivery.sha256.lowercase()) return "envelope_body_mismatch"
        if (envelope.policyVersion != delivery.revision) return "envelope_revision_mismatch"
        if (envelope.signingKeyId != delivery.keyId) return "envelope_key_mismatch"
        if (binding == null) return "envelope_unbound"
        if (envelope.deviceId != binding.deviceId) return "envelope_device_mismatch"
        if (envelope.familyId != binding.familyId) return "envelope_family_mismatch"
        if (!issuedAtIsInstant(envelope.issuedAt)) return "envelope_issued_at_invalid"

        val decoder = Base64.getDecoder()
        val cipher =
            runCatching { decoder.decode(delivery.signature) }
                .getOrElse { return "signature_not_base64" }
        if (cipher.size != 64) return "signature_invalid"
        val valid =
            runCatching {
                PolicyEnvelopeCheck.verifySignature(verifierPem, parsed.signedBytes, cipher)
            }.getOrDefault(false)
        return if (valid) null else "signature_invalid"
    }

    /**
     * RFC 3339, UTC, with a `Z`. Strict on purpose: the server writes this with millisecond
     * precision, and an instant the phone parses differently from Postgres is an instant that
     * can be replayed inside a window the phone believes is closed.
     */
    private fun issuedAtIsInstant(value: String): Boolean =
        ISSUED_AT.matches(value) && runCatching { java.time.Instant.parse(value) }.isSuccess

    private val ISSUED_AT = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?Z$")

    /** The v2 domain a policy must carry; named here so a refusal can quote it. */
    const val POLICY_DOMAIN: String = PolicyEnvelope.POLICY_DOMAIN
}
