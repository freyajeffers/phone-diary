package com.jeffers.phonediary.update

/**
 * The one place this app trusts a signing certificate for a package.
 *
 * Before this existed the same digest was written out in four places that cannot see each
 * other: the verifier below, the portal's release-gate page (`portal/src/lib/updates.js`),
 * the release scripts (`tools/build-release.sh`, `tools/verify-published.sh`,
 * `tools/verify-dpc-manifest.sh`) and the F-Droid watcher's pin file. Each copy was a
 * separate chance to record a different number, and a wrong number there is not a typo a
 * build notices: the updater refuses every real release, or accepts the wrong one.
 *
 * `signing-allowlist.json` beside this file is that list. `SigningAllowlistTest` reads it
 * and fails when this map and the file disagree, `tools/check-signing-allowlist.py` holds
 * the file to the release scripts and the portal, and the release pipeline refuses an APK
 * whose certificate is not in it (R10-SC-02).
 */
internal object SigningAllowlist {
    /** The package this build is, and the signer it will only ever update from. */
    const val OWN_PACKAGE = "com.jeffers.phonediary"

    /** package -> lowercase, separator-free SHA-256 of the signing certificate. */
    val trustedSigners: Map<String, String> =
        mapOf(
            OWN_PACKAGE to
                "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723",
            "com.jeffers.pantrycraft" to
                "3dc21064c2dfbea69d65c5bee7aba930adf085b3d80abe3b478987d7324cd914",
        )

    fun trustedSigner(packageName: String): String? = trustedSigners[packageName]
}
