package com.jeffers.phonediary.guard

/**
 * Pure scheduling and eligibility policy for periodic screen captures.
 */
object ScreenCaptureTick {
    private const val MIN_DELAY_SECONDS = 5L
    private const val MAX_DELAY_SECONDS = 600L
    private const val MILLIS_PER_SECOND = 1_000L

    /** Returns a bounded delay for the screen-capture timer. */
    fun delayMillis(seconds: Long): Long {
        val boundedSeconds = seconds.coerceIn(MIN_DELAY_SECONDS, MAX_DELAY_SECONDS)
        return boundedSeconds * MILLIS_PER_SECOND
    }

    /** Returns whether a periodic screen capture may read the target package. */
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
