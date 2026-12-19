package com.jeffers.phonediary.guard

/**
 * Pure scheduling and eligibility policy for periodic screen captures.
 *
 * ## Truth table for [shouldCaptureOnTick]
 *
 * Every row must hold; a single `false` vetoes the capture. Rows are listed in the
 * order they are checked, so an earlier veto is never overridden by a later `true`.
 *
 * | Row | Vetoes the capture when |
 * |---|---|
 * | `pkg != ownPkg` | the focused window is our own screen (guard, block screen, settings) |
 * | `gateOpen` | the collection gate is closed: emergency stop, or no child consent at all |
 * | `consentAllowed` | the device-level gate refuses the `screen_text` category |
 * | `"screen_text" in requiredCategories` | the published policy did not ask for screen text |
 * | `pkg !in blocked` | the family blocked this app for this child |
 * | `interactive` | the screen is off |
 * | `!keyguardLocked` | the screen is locked |
 *
 * The power and keyguard rows apply on every capture path, including the
 * foreground-event path, even though a window event implies a visible window: a
 * sleeping or locked screen is never content the child could be reading, and a
 * window event can race in just as the screen goes off. A `true` result only means
 * a window may be read; the caller still applies its per-package cooldown.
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
