package com.jeffers.phonediary.update

import android.util.Log
import com.jeffers.phonediary.admin.RekorTransparency
import com.jeffers.phonediary.admin.RekorVerifier

/**
 * The trust decisions the gate needs, isolated so the gate itself has no key parameters.
 *
 * The compiled-in pin ([PinnedReleaseTrust]) is the only implementation production uses: the
 * repository key that signed `entry.jar`, and the Sigstore Rekor key. A test that needs a fixture
 * key passes its own implementation through the internal overload; no production caller can, and
 * [PackageReleaseGatesPinTest] enforces that.
 */
interface ReleaseTrust {
    /** Null when the entry jar is genuine, pinned, and names the index this release came from. */
    fun verifyEntryJar(
        outcome: FdroidEntryJar.Outcome?,
        indexBytes: ByteArray,
        packageName: String,
        release: FdroidRelease,
        highestAcceptedTimestamp: Long,
    ): String?

    /** Null when the SET is signed by the pinned log key and matches its body. */
    fun verifySet(proof: RekorVerifier.Proof): String?

    /** Null when the tree head is signed by the pinned log key and contains the proof. */
    fun verifyInclusion(
        proof: RekorVerifier.Proof,
        treeHead: RekorTransparency.SignedTreeHead,
    ): String?
}

object PinnedReleaseTrust : ReleaseTrust {
    override fun verifyEntryJar(
        outcome: FdroidEntryJar.Outcome?,
        indexBytes: ByteArray,
        packageName: String,
        release: FdroidRelease,
        highestAcceptedTimestamp: Long,
    ): String? {
        if (outcome == null) return "entry_jar_missing"
        return when (val accepted = FdroidEntryJar.accept(outcome, indexBytes, highestAcceptedTimestamp)) {
            is FdroidEntryJar.Outcome.Refused -> accepted.reason
            is FdroidEntryJar.Outcome.Signed ->
                when {
                    !accepted.signerSha256.equals(
                        FdroidIndexVerifier.PINNED_ENTRY_SIGNER_SHA256,
                        ignoreCase = true,
                    ) -> "entry_jar_signer_not_pinned"

                    !FdroidUpdateIndex.containsRelease(indexBytes, packageName, release) ->
                        "release_not_in_signed_index"

                    else -> null
                }
        }
    }

    override fun verifySet(proof: RekorVerifier.Proof): String? {
        if (!proof.logIdHex.equals(RekorVerifier.LOG_ID_HEX, ignoreCase = true)) return "rekor_set_not_pinned"
        return if (RekorTransparency.verifySet(proof)) null else "rekor_set_invalid"
    }

    override fun verifyInclusion(
        proof: RekorVerifier.Proof,
        treeHead: RekorTransparency.SignedTreeHead,
    ): String? = RekorTransparency.verifyInclusion(proof, treeHead)
}

/**
 * Fail-closed, ordered gates for every package submitted to PackageInstaller (R9-UP-01..03).
 *
 * The order is the security order, not a performance order:
 *
 * 1. [Gate.ENTRY_JAR] — the signed `entry.jar` is genuine, carries exactly the pinned repository
 *    key, names the index bytes this release was parsed from, and that index contains this exact
 *    version/hash/signer. Everything the phone acts on arrives through that chain, so a release
 *    that cannot be tied to it is refused before any transparency work is done.
 * 2. [Gate.REKOR_SET] — a SET exists and is signed by the pinned Rekor key for the entry's body.
 * 3. [Gate.REKOR_INCLUSION] — the inclusion path is present, the tree head is signed by the same
 *    pinned key and binds the proof's size/root, the path reconstructs that root under RFC 6962,
 *    the logged body is this exact archive, and the entry is inside the freshness window.
 * 4. [Gate.POLICY] — the compiled signer allowlist names the release, the staged bytes are the
 *    indexed bytes, the proof names the same archive, and the candidate is newer than what is
 *    installed.
 *
 * The caller supplies the evidence the download/staging path produced; this object never re-reads
 * a cache path. The APK digest passed here is the digest computed while the bytes were written
 * into the PackageInstaller session, so the last gate checks the bytes that are about to be
 * committed rather than a file that might have changed since.
 *
 * A failure is short-circuited and reported with the first failing gate, so an attacker cannot
 * learn that a later check would have passed by observing which error came back. Every evaluated
 * gate is still passed to the audit callback.
 */
internal object PackageReleaseGates {
    private const val TAG = "PD_UPDATE_GATES"

    enum class Gate {
        ENTRY_JAR,
        REKOR_SET,
        REKOR_INCLUSION,
        POLICY,
    }

    data class Evidence(
        val packageName: String,
        val release: FdroidRelease,
        val installedVersionCode: Long,
        /** The exact index bytes the release was parsed from. */
        val indexBytes: ByteArray,
        /** The outcome of verifying the signed `entry.jar` that accompanied those bytes. */
        val entryJar: FdroidEntryJar.Outcome?,
        /** SHA-256 of the bytes staged into the install session (the bytes about to commit). */
        val stagedSha256: String,
        /** The transparency claim carried by the signed index, when it has one. */
        val proof: PackageReleaseProof?,
        val highestAcceptedIndexTimestamp: Long,
        val nowEpochMillis: Long,
    )

    data class GateResult(
        val gate: Gate,
        val passed: Boolean,
        val reason: String? = null,
    )

    data class Evaluation(
        val results: List<GateResult>,
    ) {
        val allowed: Boolean get() = results.all(GateResult::passed)
        val failure: GateResult? get() = results.firstOrNull { !it.passed }
    }

    /** Production entry point: the compiled-in pins, no caller-supplied key. */
    fun evaluate(
        evidence: Evidence,
        audit: (GateResult) -> Unit = ::audit,
    ): Evaluation = evaluate(evidence, PinnedReleaseTrust, audit)

    /** Test seam: a fixture trust implementation. Internal, so production callers cannot reach it. */
    @Suppress("CyclomaticComplexMethod") // one named refusal per gate, in a fixed order
    internal fun evaluate(
        evidence: Evidence,
        trust: ReleaseTrust,
        audit: (GateResult) -> Unit,
    ): Evaluation {
        val results = mutableListOf<GateResult>()

        fun record(
            gate: Gate,
            passed: Boolean,
            reason: String? = null,
        ): Boolean {
            val result = GateResult(gate, passed, reason)
            results += result
            audit(result)
            return passed
        }

        // Gate 1 — the signed index and the entry jar that vouches for it.
        val entryFailure =
            when (val outcome = evidence.entryJar) {
                null -> "entry_jar_missing"
                else ->
                    trust.verifyEntryJar(
                        outcome,
                        evidence.indexBytes,
                        evidence.packageName,
                        evidence.release,
                        evidence.highestAcceptedIndexTimestamp,
                    )
            }
        if (!record(Gate.ENTRY_JAR, entryFailure == null, entryFailure)) return Evaluation(results)

        // Gate 2 — the SET that signs the log entry.
        val logged = evidence.proof
        val rekor = logged?.rekor
        val setFailure = if (rekor == null) "rekor_set_missing" else trust.verifySet(rekor)
        if (!record(Gate.REKOR_SET, setFailure == null, setFailure)) return Evaluation(results)
        // Gate 2 passes only when both are present, so this is unreachable today; it fails closed
        // rather than returning an allowed evaluation that skipped the remaining gates.
        val entry = logged
        val entryRekor = rekor
        if (entry == null || entryRekor == null) {
            record(Gate.REKOR_INCLUSION, passed = false, reason = "rekor_proof_missing")
            return Evaluation(results)
        }

        // Gate 3 — the inclusion proof, the signed tree head, and binding to this archive.
        val inclusionFailure =
            when {
                entryRekor.inclusionHashesHex.isEmpty() -> "rekor_inclusion_missing"
                entry.treeHead == null -> "rekor_tree_head_missing"
                else -> {
                    val headFailure = trust.verifyInclusion(entryRekor, entry.treeHead)
                    when {
                        headFailure != null -> headFailure
                        else -> {
                            val bodyDigest =
                                runCatching {
                                    java.util.Base64
                                        .getDecoder()
                                        .decode(entryRekor.bodyBase64)
                                }.getOrNull()?.let(RekorVerifier::recordedDigest)
                            when {
                                bodyDigest == null -> "rekor_body_unreadable"
                                !bodyDigest.equals(evidence.release.sha256, ignoreCase = true) ->
                                    "rekor_body_digest_mismatch"

                                !fresh(entryRekor.integratedTime, evidence.nowEpochMillis) ->
                                    "rekor_entry_not_fresh"

                                else -> null
                            }
                        }
                    }
                }
            }
        if (!record(Gate.REKOR_INCLUSION, inclusionFailure == null, inclusionFailure)) return Evaluation(results)

        // Gate 4 — the compiled policy: signer allowlist, digest binding, monotonicity.
        val policyFailure =
            when {
                !entry.packageName.equals(evidence.packageName, ignoreCase = true) ||
                    entry.versionCode != evidence.release.versionCode -> "proof_identity_mismatch"

                !FdroidIndexVerifier.verifySigner(evidence.packageName, evidence.release.signerDigests) ->
                    "policy_signer_not_allowed"

                !evidence.stagedSha256.equals(evidence.release.sha256, ignoreCase = true) ->
                    "staged_digest_mismatch"

                !entry.apkSha256.equals(evidence.release.sha256, ignoreCase = true) ->
                    "proof_digest_mismatch"

                evidence.release.versionCode.toLong() <= evidence.installedVersionCode ->
                    "version_not_newer"

                else -> null
            }
        record(Gate.POLICY, policyFailure == null, policyFailure)
        return Evaluation(results)
    }

    fun requireAllowed(evidence: Evidence): Evaluation {
        val evaluation = evaluate(evidence)
        val failure = evaluation.failure
        if (failure != null) {
            throw SecurityException(
                "package release gate ${failure.gate.name.lowercase()} failed: ${failure.reason}",
            )
        }
        return evaluation
    }

    private fun fresh(
        integratedSeconds: Long,
        nowMillis: Long,
    ): Boolean {
        if (integratedSeconds <= 0L) return false
        val now = nowMillis / 1_000L
        return integratedSeconds - now <= RekorVerifier.MAX_FUTURE_SKEW_SECONDS &&
            now - integratedSeconds <= RekorVerifier.MAX_ENTRY_AGE_SECONDS
    }

    private fun audit(result: GateResult) {
        val message = "gate=${result.gate.name.lowercase()} passed=${result.passed} reason=${result.reason ?: "none"}"
        if (result.passed) Log.i(TAG, message) else Log.w(TAG, message)
    }
}
