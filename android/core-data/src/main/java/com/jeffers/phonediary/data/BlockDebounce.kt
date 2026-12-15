package com.jeffers.phonediary.data

/**
 * One guard per app, so a relaunch race in one app cannot silently excuse another.
 *
 * The block screen clears itself when its app is released, so the guard has to swallow the
 * half-second burst of window events that arrives while it is finishing — otherwise the
 * screen reopens faster than the child can read it. That guard was a single scalar: any
 * block within the window was dropped, whichever app asked. A child with two apps over
 * budget could therefore open the first, see its block screen, and open the second within
 * the window and be let through with no screen at all (R12-A1-07).
 *
 * Per-app is the honest unit: the burst a guard is suppressing is *one* app's relaunch, and
 * two different apps are two different questions. [admit] also drops entries whose window
 * has passed, so a phone that opens hundreds of apps in a day does not accumulate them.
 *
 * The policy that was consulted does not matter here — the caller has already decided the
 * app should be blocked. This only answers "did we just do this, for this app, too recently
 * to be worth doing again".
 */
class BlockDebounce(
    private val windowMillis: Long = DEFAULT_WINDOW_MILLIS,
) {
    private val lastAtByPackage = mutableMapOf<String, Long>()

    /** True when a block for [packageName] should be shown now; records it when it is. */
    fun admit(
        packageName: String,
        nowMillis: Long,
    ): Boolean {
        lastAtByPackage.entries.removeAll { nowMillis - it.value >= windowMillis }
        val previous = lastAtByPackage[packageName]
        if (previous != null && nowMillis - previous < windowMillis) return false
        lastAtByPackage[packageName] = nowMillis
        return true
    }

    /** Apps currently inside the window. Test seam, and bounded by construction. */
    fun trackedPackages(): Set<String> = lastAtByPackage.keys.toSet()

    companion object {
        /** Long enough to cover a relaunch burst, short enough that a real retry still lands. */
        const val DEFAULT_WINDOW_MILLIS: Long = 1_200L
    }
}
