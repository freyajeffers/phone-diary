package com.jeffers.phonediary.update

import com.jeffers.phonediary.data.ManagedDevicePolicy
import java.time.Instant

/**
 * What the phone will install, as the parent pinned it (R9-UP-03).
 *
 * A Device Owner installs for the family, so the repository's signature answers a narrower
 * question than it looks like it does: it says *the release key produced this*, not *this
 * family agreed to it*. Whoever holds that key — the maintainer, a compromised build host, a
 * mirror operator with the signing key — can push a build the parents never saw. The gate is
 * the missing statement: a hash the parent pinned inside the signed policy, for one package at
 * one version.
 *
 * Two rules make the gate a narrowing control rather than a replacement one:
 *
 * - the compiled-in signer allowlist is still checked first, so a gate can never authorise a
 *   package the build does not already trust;
 * - the gate can only refuse. A matching gate does not skip any other check, it merely stops
 *   being the reason to refuse.
 *
 * The pure decision lives here because it is the part that has to be provable without a
 * device: everything else in the updater is transport.
 */
object PackageReleaseGate {
    const val REASON_VERSION_NOT_NEWER = "version_not_newer"
    const val REASON_GATE_MISSING = "release_gate_missing"
    const val REASON_NOT_INSTALLED = "curated_package_not_installed"
    const val REASON_GATE_MISMATCH = "release_gate_mismatch"
    const val REASON_APK_SHA256_MISMATCH = "apk_sha256_mismatch"
    const val REASON_GATE_EXPIRED = "release_gate_expired"

    sealed interface Verdict {
        data object Allowed : Verdict

        data class Refused(
            val reason: String,
        ) : Verdict
    }

    /** The candidate the index is offering, and the state of what is on the phone. */
    data class Candidate(
        val packageName: String,
        val versionCode: Int,
        val sha256: String,
        val installedVersionCode: Long,
        val installed: Boolean,
        val curated: Boolean,
    )

    @Suppress("ReturnCount") // one named refusal per rule, which is the point of the codes
    fun decide(
        gate: ManagedDevicePolicy.ReleaseGate?,
        candidate: Candidate,
        nowEpochMillis: Long,
    ): Verdict {
        // Monotonic anti-rollback beats any gate: a pin naming an older build is not a licence
        // to go backwards.
        if (candidate.versionCode <= candidate.installedVersionCode) {
            return Verdict.Refused(REASON_VERSION_NOT_NEWER)
        }
        if (gate == null) {
            // Our own app keeps updating on the repository signature alone — that is what every
            // single-custody family has relied on. Nobody else is offered that: a curated
            // package installed on a parent's behalf needs a parent's approval to exist.
            return if (candidate.curated) Verdict.Refused(REASON_GATE_MISSING) else Verdict.Allowed
        }
        if (candidate.curated && !candidate.installed) {
            // Installing a package that is not there is a decision, not an update.
            return Verdict.Refused(REASON_NOT_INSTALLED)
        }
        if (gate.packageName != candidate.packageName || gate.versionCode != candidate.versionCode) {
            return Verdict.Refused(REASON_GATE_MISMATCH)
        }
        if (gate.apkSha256s.none { approved -> approved.equals(candidate.sha256, ignoreCase = true) }) {
            return Verdict.Refused(REASON_APK_SHA256_MISMATCH)
        }
        if (isExpired(gate, nowEpochMillis)) return Verdict.Refused(REASON_GATE_EXPIRED)
        return Verdict.Allowed
    }

    fun allowed(
        gate: ManagedDevicePolicy.ReleaseGate?,
        candidate: Candidate,
        nowEpochMillis: Long,
    ): Boolean = decide(gate, candidate, nowEpochMillis) == Verdict.Allowed

    /**
     * An expiry that cannot be read is an expiry that has passed: a gate whose date the parser
     * does not understand must not become an unbounded approval.
     */
    private fun isExpired(
        gate: ManagedDevicePolicy.ReleaseGate,
        nowEpochMillis: Long,
    ): Boolean {
        val raw = gate.expiresAt ?: return false
        val expiresAt = runCatching { Instant.parse(raw) }.getOrNull() ?: return true
        return !Instant.ofEpochMilli(nowEpochMillis).isBefore(expiresAt)
    }
}
