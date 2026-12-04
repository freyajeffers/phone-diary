package com.jeffers.phonediary.update

/**
 * Trust policy for the F-Droid-compatible repository.
 *
 * The index hash and size prove transport integrity; the signer allowlist proves that the APK
 * came from the release key this application was built to trust. Both checks are required before
 * a Device Owner PackageInstaller session is committed.
 */
object FdroidIndexVerifier {
    const val REPOSITORY_BASE_URL = "https://fdroid.freyajeffers.rocks/repo/"
    const val INDEX_URL = REPOSITORY_BASE_URL + "index-v2.json"
    const val MAX_APK_BYTES = 250L * 1024 * 1024

    private val trustedSigners =
        mapOf(
            "com.jeffers.phonediary" to
                "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723",
            "com.jeffers.pantrycraft" to
                "3dc21064c2dfbea69d65c5bee7aba930adf085b3d80abe3b478987d7324cd914",
        )

    fun trustedSigner(packageName: String): String? = trustedSigners[packageName]

    fun verifySigner(
        packageName: String,
        certificateDigests: Set<String>,
    ): Boolean {
        val trusted = trustedSigner(packageName) ?: return false
        return certificateDigests.any { it.equals(trusted, ignoreCase = true) }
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
}
