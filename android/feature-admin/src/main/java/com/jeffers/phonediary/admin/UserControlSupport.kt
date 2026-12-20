package com.jeffers.phonediary.admin

import android.os.Build

/**
 * `setUserControlDisabledPackages()` — the call that takes Force Stop and Clear Storage away.
 *
 * It has been public since API 30 (Android 11), but every call site in this module carried an
 * `UPSIDE_DOWN_CAKE` (API 34) guard, so on an Android 13 phone the call never ran and the
 * child could Force Stop or Clear Storage Phone Diary from Settings. Clearing storage is a
 * full local reset: the paired identity, the policy cache and the usage ledger all go, and the
 * guard starts from nothing.
 *
 * The minimum is the platform's own answer, not the version this project happened to test on:
 * `minSdk` is 33 here, so on every supported phone the call is available and the guard is
 * documentation rather than a branch. Keeping the check (instead of deleting it) is what lets
 * a unit test state the boundary — `available(29)` false, `available(30)` true — without a
 * device, and what stops a future `minSdk` drop from calling into a platform that has no such
 * method.
 *
 * One wrapper, not eight: the audit found the same wrong constant copied into six files, and a
 * second copy would be a second chance to get it wrong.
 */
object UserControlSupport {
    /** The platform level `setUserControlDisabledPackages()` was added in. */
    const val MIN_API: Int = Build.VERSION_CODES.R

    /** Whether the user-control list can be read and written on this platform level. */
    fun available(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= MIN_API

    /** Runs a user-control DPM operation only on platforms that expose the method. */
    inline fun ifAvailable(
        sdkInt: Int = Build.VERSION.SDK_INT,
        operation: () -> Unit,
    ): Boolean {
        if (!available(sdkInt)) return false
        operation()
        return true
    }
}
