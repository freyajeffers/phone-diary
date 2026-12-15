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
 * one decision, and re-asks the archive on disk just before the session is committed.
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
     * The bytes on disk, asked again just before the session is committed.
     *
     * The index's hash was verified while the file was fetched, and a pin was checked against
     * the index before it was; both of those describe intentions. This reads the archive that
     * is about to be installed — its SHA-256 and its own signing certificates — so a mirror that
     * swapped the file mid-flight, or a cache somebody else wrote to, is refused where it would
     * otherwise become the running app. The refusal is a `SecurityException`, which the caller
     * already treats as a failed attempt: nothing is submitted, and the file is purged.
     */
    fun verifyDownloaded(
        context: Context,
        pin: SelfUpdatePin?,
        apk: java.io.File,
        release: FdroidRelease,
    ) {
        if (pin == null) return
        val digest = FdroidUpdateVerifier.sha256Hex(apk)
        val verdict =
            SelfUpdateReleaseGate.recheck(
                pin = pin,
                actualSha256 = digest,
                archiveSignerDigests = SelfUpdatePackageInstaller.archiveSignerDigests(context, apk).orEmpty(),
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
