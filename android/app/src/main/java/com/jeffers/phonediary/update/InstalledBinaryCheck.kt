package com.jeffers.phonediary.update

import com.jeffers.phonediary.data.SelfUpdatePin

/**
 * Was the binary that is running the one the family approved? (KB-W12-02D, RG-14)
 *
 * A pin answers the question before an install; this answers it afterwards, and the two are not
 * the same question. Once a phone can only install a pinned build, the remaining way to change
 * what it runs is to change it *outside* the updater — an ADB install, a sideload, a maintainer
 * with the release key and physical access — and nothing in the install path sees that happen.
 * `MY_PACKAGE_REPLACED` fires after any replacement, including those, so this is where the phone
 * can notice that the binary it woke up on is not the one it was told to run.
 *
 * The comparison is deliberately narrow, because a false alarm here is costly: it is the alert a
 * parent will act on, and one that fires on every healthy phone teaches her to ignore the next.
 * The running binary is reported only when it is at or past the pinned version and its bytes
 * differ — before that, "different" is simply "the update has not been installed yet".
 */
object InstalledBinaryCheck {
    const val UNAPPROVED_BINARY_DETECTED = "UNAPPROVED_BINARY_DETECTED"

    /** What was verified and handed to Android, and therefore expected to be running. */
    data class Approved(
        val versionCode: Long,
        val sha256: String,
    )

    /**
     * A reason code when the running binary is not approved, or null when there is nothing to
     * say.
     *
     * @param latched whether this household is in split custody. An unlatched family has not
     *   asked for this check and gets no alert: it keeps updating on the repository signature
     *   alone, which is the behaviour every family had before this feature.
     * @param pin the parent's pin from the accepted policy, if any.
     * @param runningSha256 the SHA-256 of the installed APK, or null when it cannot be read
     *   (`sourceDir` is not always readable). Unreadable is not an alarm: a phone that cannot
     *   prove the mismatch must not claim one.
     */
    fun verdict(
        latched: Boolean,
        pin: SelfUpdatePin?,
        runningVersionCode: Long,
        runningSha256: String?,
        approved: Approved?,
    ): String? {
        if (!latched || runningSha256 == null) return null
        val handed = approved
        if (handed != null &&
            runningVersionCode == handed.versionCode &&
            !handed.sha256.equals(runningSha256, ignoreCase = true)
        ) {
            return UNAPPROVED_BINARY_DETECTED
        }
        val pinned = pin ?: return null
        if (runningVersionCode < pinned.versionCode) return null
        return if (pinned.apkSha256.equals(runningSha256, ignoreCase = true)) null else UNAPPROVED_BINARY_DETECTED
    }

    /** The receipt line, with both hashes, so a parent can compare them. */
    fun receipt(
        runningVersionCode: Long,
        runningSha256: String,
        expected: String?,
    ): String {
        val line =
            "version=$runningVersionCode running=${runningSha256.take(16)} expected=${expected?.take(16) ?: "none"}"
        return line
    }
}
