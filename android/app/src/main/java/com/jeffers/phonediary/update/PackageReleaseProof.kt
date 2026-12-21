package com.jeffers.phonediary.update

import com.jeffers.phonediary.admin.RekorTransparency
import com.jeffers.phonediary.admin.RekorVerifier

/**
 * The transparency claim that accompanies one release in the signed F-Droid index (R9-UP-01..03).
 *
 * A signed index proves *the repository* published a version and an archive hash. It does not by
 * itself prove the entry is in an append-only log that a third party can watch, so the index can
 * carry the release's Rekor record: the hashedrekord body, the SET that signed it, the inclusion
 * path and the signed tree head the path is checked against.
 *
 * Every field is required to be present and non-empty for a gate to pass. A missing proof is a
 * refused install, not an empty one — that is the whole point of running the gates before
 * [com.jeffers.phonediary.update.SelfUpdatePackageInstaller.submit] creates a session.
 *
 * The parser is tolerant about unknown JSON keys (F-Droid adds fields over time) but strict about
 * the ones this gate reads: a malformed value is a missing proof, never a default.
 */
data class PackageReleaseProof(
    val packageName: String,
    val versionCode: Int,
    val apkSha256: String,
    val rekor: RekorVerifier.Proof?,
    val treeHead: RekorTransparency.SignedTreeHead?,
) {
    fun isComplete(): Boolean =
        packageName.isNotBlank() &&
            versionCode > 0 &&
            apkSha256.matches(Sha256) &&
            rekor != null &&
            treeHead != null

    companion object {
        /** The shape of a SHA-256 in hex, lowercase or uppercase. */
        val Sha256 = Regex("[0-9a-fA-F]{64}")
    }
}
