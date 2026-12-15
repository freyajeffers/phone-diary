package com.jeffers.phonediary.update

import com.jeffers.phonediary.data.SelfUpdatePin
import java.time.Instant

/**
 * The phone's own update gate: what a latched household agreed to run (KB-W12-02D).
 *
 * A Device Owner installs for the family, so the repository's signature answers a narrower
 * question than it looks like it does — *the maintainer's key produced this* — and never *this
 * family agreed to it*. Whoever holds that key can publish a build the parents never saw, and
 * until this gate existed the phone would install it while the panel said the updater was on.
 * [SelfUpdatePin] is the missing statement: one archive, one version code, one signer, and a
 * deadline, all inside the signed policy.
 *
 * Three properties are load-bearing, and each is a rule below rather than a comment:
 *
 * - **Narrowing, never widening.** The compiled-in signer allowlist is checked first and the
 *   pin must name *that* signer. A pin can therefore only ever refuse; it can never authorise a
 *   package the build does not already trust.
 * - **Monotonic before anything else.** A pin naming an older build is not a licence to go
 *   backwards: Android's own anti-rollback is checked before the pin is even looked at, which is
 *   also what stops a maintainer erasing a bad release by republishing an old one.
 * - **No clock, no install.** The expiry only means something against a time the phone did not
 *   choose, so an unanchored clock refuses instead of comparing wall time that a child (or an
 *   attacker with a settings screen) can move.
 *
 * The pure decision lives here because it is the part that has to be provable without a device:
 * everything else in the updater is transport.
 */
object SelfUpdateReleaseGate {
    const val REASON_AWAITING_PIN = "awaiting_parent_pin"
    const val REASON_VERSION_NOT_NEWER = "version_not_newer"
    const val REASON_VERSION_MISMATCH = "version_code_mismatch"
    const val REASON_APK_SHA256_MISMATCH = "apk_sha256_mismatch"
    const val REASON_SIGNER_NOT_TRUSTED = "signer_not_trusted"
    const val REASON_GATE_EXPIRED = "release_gate_expired"
    const val REASON_CLOCK_UNANCHORED = "clock_unanchored"

    sealed interface Verdict {
        data object Allowed : Verdict

        data class Refused(
            val reason: String,
        ) : Verdict
    }

    /** What the repository is offering, and what is on the phone. */
    data class Candidate(
        val versionCode: Int,
        val sha256: String,
        val signerDigests: Set<String>,
        val installedVersionCode: Long,
    )

    /**
     * The phone's idea of now.
     *
     * [anchored] is the whole point: a phone that has not synced since its last boot has a wall
     * clock and nothing more, and an expiry compared against a clock the user can set is not a
     * deadline. `W12-02C`'s [com.jeffers.phonediary.data.CustodyLatch] answers the other
     * question, whether a pin is required at all.
     */
    data class Clock(
        val nowMillis: Long,
        val anchored: Boolean,
    )

    /**
     * The pre-download decision, made before a byte is fetched.
     *
     * @param pin the parent's pin from the accepted policy, or null when she has not approved a
     *   build for this household yet.
     * @param latched whether this family is in split custody — the state in which "the
     *   repository signed it" stops being enough.
     * @param trustedSigner the signer this build trusts for its own package
     *   (`FdroidIndexVerifier.trustedSigner`).
     */
    fun decide(
        pin: SelfUpdatePin?,
        latched: Boolean,
        candidate: Candidate,
        clock: Clock,
        trustedSigner: String?,
    ): Verdict {
        // Android's own anti-rollback, and it beats the pin: an approval is not permission to
        // go backwards.
        if (candidate.versionCode.toLong() <= candidate.installedVersionCode) {
            return Verdict.Refused(REASON_VERSION_NOT_NEWER)
        }
        if (pin == null) {
            // A single-custody household keeps updating on the repository signature alone —
            // that is what every family had before this feature. A latched one installs
            // nothing until a parent pins a build.
            return if (latched) Verdict.Refused(REASON_AWAITING_PIN) else Verdict.Allowed
        }
        return decidePinned(pin, candidate, clock, trustedSigner)
    }

    /**
     * The post-download check, run against the bytes on disk just before the session commits.
     *
     * The index's hash was verified while the file was fetched; this asks the file again, so a
     * mirror that swapped the artifact between the two reads, or a cache that was written to in
     * between, is caught where it would otherwise be installed. `archiveSignerDigests` comes
     * from the archive itself (`PackageManager.getPackageArchiveInfo`), not from the index.
     */
    fun recheck(
        pin: SelfUpdatePin,
        actualSha256: String,
        archiveSignerDigests: Set<String>,
    ): Verdict {
        if (!pin.apkSha256.equals(actualSha256, ignoreCase = true)) {
            return Verdict.Refused(REASON_APK_SHA256_MISMATCH)
        }
        val signer = archiveSignerDigests.singleOrNull()
        if (signer == null || !pin.signerSha256.equals(signer, ignoreCase = true)) {
            return Verdict.Refused(REASON_SIGNER_NOT_TRUSTED)
        }
        return Verdict.Allowed
    }

    @Suppress("ReturnCount") // one named refusal per rule, which is the point of the codes
    private fun decidePinned(
        pin: SelfUpdatePin,
        candidate: Candidate,
        clock: Clock,
        trustedSigner: String?,
    ): Verdict {
        if (pin.versionCode != candidate.versionCode) return Verdict.Refused(REASON_VERSION_MISMATCH)
        if (!pin.apkSha256.equals(candidate.sha256, ignoreCase = true)) {
            return Verdict.Refused(REASON_APK_SHA256_MISMATCH)
        }
        // The signer the parent pinned must be the one this build already trusts, and the index
        // must name exactly that signer. Both halves matter: the first stops a pin widening the
        // allowlist, the second stops a repository advert whose signer was edited on a mirror.
        val trusted = trustedSigner ?: return Verdict.Refused(REASON_SIGNER_NOT_TRUSTED)
        if (!pin.signerSha256.equals(trusted, ignoreCase = true)) {
            return Verdict.Refused(REASON_SIGNER_NOT_TRUSTED)
        }
        val indexed = candidate.signerDigests.singleOrNull()
        if (indexed == null || !pin.signerSha256.equals(indexed, ignoreCase = true)) {
            return Verdict.Refused(REASON_SIGNER_NOT_TRUSTED)
        }
        if (!clock.anchored) return Verdict.Refused(REASON_CLOCK_UNANCHORED)
        return if (expiredAt(pin, clock.nowMillis)) Verdict.Refused(REASON_GATE_EXPIRED) else Verdict.Allowed
    }

    /**
     * An expiry that cannot be read has passed.
     *
     * The policy validator refuses a malformed stamp, so this is the belt to that braces: a
     * `2026-02-30T00:00:00Z` passes a shape check and throws in the parser, and turning a
     * parser failure into "allowed" would make the one field that bounds an approval the one
     * field an attacker could break.
     */
    private fun expiredAt(
        pin: SelfUpdatePin,
        nowMillis: Long,
    ): Boolean {
        val expiresAt = runCatching { Instant.parse(pin.expiresAt) }.getOrNull() ?: return true
        return !Instant.ofEpochMilli(nowMillis).isBefore(expiresAt)
    }
}
