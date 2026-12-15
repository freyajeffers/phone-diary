package com.jeffers.phonediary.update

import com.jeffers.phonediary.data.SelfUpdatePin

/**
 * Trust policy for the F-Droid-compatible repository.
 *
 * Three statements have to be true before a Device Owner PackageInstaller session is committed,
 * and they are separate on purpose because each is checked against a different thing:
 *
 * - the *index* was signed by the repository key this build pins ([PINNED_ENTRY_SIGNER_SHA256],
 *   `FdroidEntryJar`), so the version and hash the phone is about to act on are the repository's
 *   words rather than whatever a mirror served;
 * - the *archive* was signed by the release key this application was built to trust, with a
 *   single signer ([trustedSigner]);
 * - the *bytes* are the archive the index named, which is proven while they are staged rather
 *   than before (`SelfUpdatePackageInstaller.stageBytes`).
 */
object FdroidIndexVerifier {
    const val REPOSITORY_BASE_URL = "https://fdroid.freyajeffers.rocks/repo/"
    const val INDEX_URL = REPOSITORY_BASE_URL + "index-v2.json"
    const val ENTRY_JAR_URL = REPOSITORY_BASE_URL + FdroidEntryJar.ENTRY_JAR_NAME
    const val MAX_APK_BYTES = 250L * 1024 * 1024

    /**
     * SHA-256 of the repository's signing certificate (`CN=vnic0`, the key that signs
     * `entry.jar`). It is a different key from the APK signing keys below: the repository key
     * vouches for the index, and each package's own key vouches for its archive.
     */
    const val PINNED_ENTRY_SIGNER_SHA256 =
        "3dbe9270ce00cd1d5717358bf06964440ef6f48f02eb41197260875add197b94"

    private val trustedSigners =
        mapOf(
            "com.jeffers.phonediary" to
                "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723",
            "com.jeffers.pantrycraft" to
                "3dc21064c2dfbea69d65c5bee7aba930adf085b3d80abe3b478987d7324cd914",
        )

    fun trustedSigner(packageName: String): String? = trustedSigners[packageName]

    /**
     * Exactly one certificate, and it is the pinned one.
     *
     * `.any{}` was the bug: an archive carrying our certificate *and* somebody else's passed,
     * which means a co-signed build — a different binary than the repository published — was
     * installable on a Device Owner phone.
     */
    fun verifySigner(
        packageName: String,
        certificateDigests: Set<String>,
    ): Boolean {
        val trusted = trustedSigner(packageName) ?: return false
        if (certificateDigests.size != 1) return false
        return certificateDigests.first().equals(trusted, ignoreCase = true)
    }

    fun verifyIndexEntry(
        release: FdroidRelease,
        packageName: String,
        installedVersionCode: Long,
    ): Boolean =
        release.size in 1..MAX_APK_BYTES &&
            release.versionCode.toLong() > installedVersionCode &&
            FdroidUpdateVerifier.matchesShape(release.sha256) &&
            verifySigner(packageName, release.signerDigests)

    fun verifyRelease(
        release: FdroidRelease,
        packageName: String,
        installedVersionCode: Long,
        certificateDigests: Set<String>,
    ): Boolean =
        release.size in 1..MAX_APK_BYTES &&
            release.versionCode.toLong() > installedVersionCode &&
            FdroidUpdateVerifier.matchesShape(release.sha256) &&
            verifySigner(packageName, release.signerDigests) &&
            verifySigner(packageName, certificateDigests)

    /**
     * The parent-pinned release gate over an index candidate (KB-W12-02D).
     *
     * `verifyRelease` asks whether this build's own key signed the archive; this asks the
     * narrower question a latched household needs answered — whether the parents pinned these
     * exact bytes, version, signer and deadline. The decision itself lives in
     * [SelfUpdateReleaseGate] so every path and test shares one statement of it; this is the
     * verifier-shaped entry point, with the package's compiled signer allowlist supplied from
     * the single [trustedSigner] map rather than by the caller.
     */
    fun verifyReleaseGate(
        release: FdroidRelease,
        packageName: String,
        installedVersionCode: Long,
        gate: SelfUpdatePin?,
        latched: Boolean,
        clock: SelfUpdateReleaseGate.Clock,
        certificateDigests: Set<String> = release.signerDigests,
    ): SelfUpdateReleaseGate.Verdict =
        SelfUpdateReleaseGate.decide(
            pin = gate,
            latched = latched,
            candidate =
                SelfUpdateReleaseGate.Candidate(
                    versionCode = release.versionCode,
                    sha256 = release.sha256,
                    signerDigests = certificateDigests,
                    installedVersionCode = installedVersionCode,
                ),
            clock = clock,
            trustedSigner = trustedSigner(packageName),
        )
}
