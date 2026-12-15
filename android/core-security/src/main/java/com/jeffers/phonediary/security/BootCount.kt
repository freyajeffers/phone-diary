package com.jeffers.phonediary.security

import android.content.Context
import android.provider.Settings

/**
 * Which boot this is, as the platform counts them.
 *
 * `elapsedRealtime` is a monotonic clock, but only inside one boot: it restarts at zero on
 * every reboot, so a deadline measured against it is a statement about a specific boot and
 * about nothing after it. `Settings.Global.BOOT_COUNT` is the platform's own count of how
 * many times the phone has booted, and it is readable without a permission on every version
 * this app supports (the floor is API 31), which makes it the identity such a deadline has
 * to be filed under.
 *
 * [UNKNOWN] is not a fallback that guesses. A caller that cannot read the count must treat
 * it as an identity matching nothing, because the alternative is the defect R12-CR-07 names:
 * a lockout armed on a long-running boot, compared against a few seconds of uptime after a
 * restart, and a parent's code refused for as long as the previous boot had lasted.
 */
object BootCount {
    const val UNKNOWN = -1L

    /** The current boot's count, or [UNKNOWN] when this phone will not say. */
    fun read(context: Context): Long =
        runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
            .toLong()
            .takeIf { it >= 0L }
            ?: UNKNOWN
}
