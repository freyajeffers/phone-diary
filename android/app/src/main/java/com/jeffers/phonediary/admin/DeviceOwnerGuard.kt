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
     * Re-adds this app's service to the enabled list and turns the master switch on.
     *
     * @return true only when the write completed and both secure settings read back as enabled.
     */
    fun rearm(context: Context): Boolean {
        if (!isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val cr = context.contentResolver

        val rearmed =
            safeRearmAttempt {
                val current =
                    Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                val entries = current.split(':').filter { it.isNotBlank() }
                if (AccessibilityState.COMPONENT !in entries) {
                    val joined = (entries + AccessibilityState.COMPONENT).joinToString(":")
                    manager.setSecureSetting(admin, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, joined)
                }
                manager.setSecureSetting(admin, Settings.Secure.ACCESSIBILITY_ENABLED, "1")

                val readBackServices =
                    Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                val readBackMaster = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
                AccessibilityState.isOn(readBackServices, readBackMaster)
            }
        if (!rearmed) return false

        // Leave a receipt. "Not silent" was the intent, but nothing recorded the event, so the
        // only evidence was a switch in Settings the child would have to go and look at. Her
        // own list names what happened — the same promise as every other row in it.
        runCatching {
            CaptureLog.forContext(context).record(
                "GUARD_REARMED",
                "Time limits switched back on by the phone's owner",
            )
        }
        return true
    }

    /** Converts platform rejection of a re-arm attempt into a safe, retryable false result. */
    internal fun safeRearmAttempt(attempt: () -> Boolean): Boolean = runCatching(block = attempt).getOrDefault(false)
}
