package com.jeffers.phonediary.guard

/**
 * Pure scheduling and eligibility policy for periodic screen captures.
 *
 * The helper rejects captures that target this app, lack the open gate or consent,
 * omit the `screen_text` category, target a blocked package, run while the device
 * is not interactive, or run while the keyguard is locked.
 */
object ScreenCaptureTick {
    private const val MIN_DELAY_SECONDS = 5L
    private const val MAX_DELAY_SECONDS = 600L
    private const val MILLIS_PER_SECOND = 1_000L

    /**
     * Returns a bounded delay for the screen-capture timer.
     *
     * Values below five seconds are clamped to five seconds, and values above ten
     * minutes are clamped to ten minutes, before conversion to milliseconds.
     */
    fun delayMillis(seconds: Long): Long {
        val boundedSeconds = seconds.coerceIn(MIN_DELAY_SECONDS, MAX_DELAY_SECONDS)
        return boundedSeconds * MILLIS_PER_SECOND
    }

    /**
     * Returns whether a periodic screen capture may read the target package.
     *
     * The result is false if any precondition is rejected: the target package is
     * [ownPkg], the gate or consent is closed, `screen_text` is not required, the
     * target is [blocked], the device is not [interactive], or [keyguardLocked]
     * is true. Package names use exact string comparison.
     *
     * @param pkg package name currently in the foreground.
     * @param ownPkg this app's package name, which must never be captured.
     * @param gateOpen whether the capture gate is open.
     * @param consentAllowed whether the user consent permits capture.
     * @param requiredCategories categories enabled for capture; must contain `screen_text`.
     * @param blocked package names that are forbidden from capture.
     * @param interactive whether the device is currently interactive.
     * @param keyguardLocked whether the device keyguard is locked.
     */
    fun shouldCaptureOnTick(
        pkg: String,
        ownPkg: String,
        gateOpen: Boolean,
        consentAllowed: Boolean,
        requiredCategories: Set<String>,
        blocked: Set<String>,
        interactive: Boolean,
        keyguardLocked: Boolean,
    ): Boolean =
        pkg != ownPkg &&
            gateOpen &&
            consentAllowed &&
            "screen_text" in requiredCategories &&
            pkg !in blocked &&
            interactive &&
            !keyguardLocked
}
