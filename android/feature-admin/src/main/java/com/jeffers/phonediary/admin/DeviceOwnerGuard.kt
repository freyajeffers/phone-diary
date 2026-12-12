package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.provider.Settings
import com.jeffers.phonediary.data.AccessibilityState
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy

/**
 * Puts the time-limit switch back on a phone this app owns.
 *
 * A Device Owner may attempt the sanctioned Device Policy API, but Android versions may reject
 * writes to accessibility secure settings even for the owner. A rejection is handled as a
 * non-completed re-arm rather than escaping into the UI process.
 *
 * Nothing here runs on a normal install. `isDeviceOwnerApp` is false unless a parent went
 * through provisioning (a factory reset and one command), so the common case is untouched.
 *
 * The re-arm is not silent: the switch is visibly on, and the phone's own screen says limits
 * are in force. Hiding it would contradict what this app promises the child.
 */
object DeviceOwnerGuard {
    /** True when this app is the phone's owner — the only case where a write is permitted. */
    fun isOwner(context: Context): Boolean =
        runCatching {
            context.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(context.packageName) == true
        }.getOrDefault(false)

    /**
     * The decision, without Android around it: only an owner whose guard is off should act,
     * so a phone with the service already running is never touched.
     */
    fun shouldRearm(
        isOwner: Boolean,
        guardOn: Boolean,
    ): Boolean = isOwner && !guardOn

    /** A completed re-arm requires a read-back, not merely a successful API call. */
    fun isRearmComplete(
        isOwner: Boolean,
        guardOnBefore: Boolean,
        rearmSucceeded: Boolean,
        guardOnAfter: Boolean,
    ): Boolean = !isOwner || (guardOnBefore || rearmSucceeded) && guardOnAfter

    /** Re-applies the signed managed-device controls, never on a normal install. */
    fun harden(
        context: Context,
        policy: ManagedDevicePolicy,
        requiredCategories: Set<String> = emptySet(),
    ): DeviceOwnerPolicyController.Outcome = DeviceOwnerPolicyController.apply(context, policy, requiredCategories)

    /**
     * Re-asserts the owner's accessibility lock, and reports honestly that the switch itself
     * cannot be turned back on.
     *
     * Android 13 (API 33) started ignoring `setSecureSetting(ENABLED_ACCESSIBILITY_SERVICES)`
     * for a Device Owner — the write returns normally and changes nothing (R10-ADV1-03). The
     * old code did that write and then read the setting back, so it failed politely and often;
     * what it never did was tell the truth, which is that this phone needs a person to switch
     * the service back on. That is what the watchdog's notice is for.
     *
     * What the owner *can* still do is re-assert `setPermittedAccessibilityServices`, so a
     * revoked service is the only one missing rather than a phone that also permits a
     * replacement. It is attempted here and its result is recorded, not inferred.
     *
     * @return true only when the switch reads back as on, which this call cannot cause.
     */
    fun rearm(context: Context): Boolean {
        if (!isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val lockRestored =
            safeRearmAttempt { SystemAccessLocks.applyAccessibility(context, manager, admin) }
        if (guardOnNow(context)) return true
        recordUnsupportedReArm(context, lockRestored)
        return false
    }

    private fun guardOnNow(context: Context): Boolean {
        val resolver = context.contentResolver
        return AccessibilityState.isOn(
            Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0),
        )
    }

    /**
     * One receipt per boot, not one per refresh.
     *
     * The watchdog runs every fifteen minutes; a family that was told once has been told.
     */
    private fun recordUnsupportedReArm(
        context: Context,
        lockRestored: Boolean,
    ) {
        val prefs = context.getSharedPreferences("device_owner_guard", Context.MODE_PRIVATE)
        val stamp = "${android.os.Process.myPid()}:${System.currentTimeMillis() / 3_600_000L}"
        if (prefs.getString(KEY_REARM_REPORTED, null) == stamp) return
        prefs.edit().putString(KEY_REARM_REPORTED, stamp).apply()
        runCatching {
            CaptureLog.forContext(context).record(
                "GUARD_REARM_UNSUPPORTED",
                if (lockRestored) {
                    "This Android version does not let the phone's owner switch the service back on"
                } else {
                    "The owner could not restore the permitted accessibility services"
                },
            )
        }
    }

    /** Converts platform rejection of a re-arm attempt into a safe, retryable false result. */
    fun safeRearmAttempt(attempt: () -> Boolean): Boolean = runCatching(block = attempt).getOrDefault(false)

    private const val KEY_REARM_REPORTED = "rearm_reported"
}
