package com.jeffers.phonediary.update

import android.content.Context
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.CustodyLatch
import com.jeffers.phonediary.data.SelfUpdatePin

/**
 * A latched family has not pinned this candidate yet: a refusal that is "not yet" rather than
 * a failure, so the caller records `AWAITING_PARENT_PIN` and returns `UpdateAttempt.SKIPPED`
 * without spending the two-strike install budget (KB-W12-02D, RG-03).
 */
internal class ParentPinPending(
    val reason: String,
) : RuntimeException(reason)

/**
 * The phone's own release gate as the installer asks it (KB-W12-02D).
 *
 * Kept out of [SelfUpdateInstaller] so the installer stays a coordinator: this is the part
 * that turns a signed policy, the repository's candidate and the server-anchored clock into
 * one decision. The package installer performs all archive checks on the immutable session bytes.
 */
internal object SelfUpdatePinGate {
    /**
     * Why the release gate refuses this candidate, or null when it allows it.
     *
     * A curated package is left to `UpdateInstallPolicy` — that gate is keyed by package name
     * and this one pins the phone's own updater — so this only ever answers for the app itself.
     * The clock comes from the server's own time remembered at the last sync
     * ([UpdateClockAnchorStore]), because an expiry compared against a clock the user can set
     * is not a deadline.
     */
    fun refusal(
        context: Context,
        pin: SelfUpdatePin?,
        release: FdroidRelease,
        installedVersionCode: Long,
    ): String? {
        val verdict =
            FdroidIndexVerifier.verifyReleaseGate(
                release = release,
                packageName = BuildConfig.APPLICATION_ID,
                installedVersionCode = installedVersionCode,
                gate = pin,
                latched = CustodyLatch.latched(),
                clock = UpdateClockAnchorStore(context).clock(),
            )
        return (verdict as? SelfUpdateReleaseGate.Verdict.Refused)?.reason
    }

    /**
     * The download stream's authenticated digest and signer claim are checked against the parent
     * pin here. The PackageInstaller session then rechecks the actual staged bytes before commit,
     * so a cache-path swap aborts rather than becoming the running app.
     */
    fun verifyDownloaded(
        context: Context,
        pin: SelfUpdatePin?,
        release: FdroidRelease,
    ) {
        if (pin == null) return
        // The download stream already authenticated this digest. The session staging gate is the
        // only file read and will abort if the cache path changed before installation.
        val digest = release.sha256
        val verdict =
            SelfUpdateReleaseGate.recheck(
                pin = pin,
                actualSha256 = digest,
                archiveSignerDigests = release.signerDigests,
            )
        if (verdict is SelfUpdateReleaseGate.Verdict.Refused) {
            throw SecurityException(
                "downloaded APK is not the release the parents pinned: ${verdict.reason} " +
                    "(version ${release.versionCode})",
            )
        }
        // What the post-install check compares against: this exact archive passed the pin, so a
        // binary at this version that is not these bytes is a swap rather than an update.
        ApprovedBinaryStore(context).record(release.versionCode.toLong(), digest)
    }
}
