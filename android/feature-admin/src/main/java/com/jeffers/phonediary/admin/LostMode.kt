package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context

/**
 * Lost Mode: the phone says, on its own lock screen, that it is lost and who to call.
 *
 * It is two platform calls — a lock-screen message and `lockNow()` — plus one local flag,
 * and the flag exists because the message has to survive a reboot and because the ordinary
 * lock-screen line must not overwrite it the next time the policy is applied. Reading the
 * lock-screen info back to detect that would mean comparing user-visible text the platform
 * may have re-wrapped; a boolean this app wrote is the honest record of what it asked for.
 *
 * It does not wipe, uninstall or suspend anything. A phone reported lost is still a diary,
 * and the parent may find it in the sofa; erasing it on a misfired tap is the failure that
 * cannot be undone. The stronger controls — suspension of non-essential apps — stay behind
 * the existing pause and unenroll commands, which are separate decisions.
 */
object LostMode {
    private const val PREFS = "lost_mode"
    private const val KEY = "engaged"

    fun isEngaged(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    /**
     * Locks the phone and leaves the return instruction on the lock screen.
     *
     * Returns false when the phone is not a Device Owner: the message and the lock are both
     * Device Policy calls, and pretending otherwise would tell a parent their phone is
     * safely locked when nothing happened.
     */
    fun engage(
        context: Context,
        iceContact: String?,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val message = FamilyIdentity.lostScreen(iceContact)
        val set = runCatching { manager.setDeviceOwnerLockScreenInfo(admin, message) }.isSuccess
        val locked = runCatching { manager.lockNow() }.isSuccess
        if (!set && !locked) return false
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY, true)
            .apply()
        return locked
    }

    /** Puts the ordinary line back and clears the flag; safe to call when not engaged. */
    fun clear(
        context: Context,
        iceContact: String?,
    ) {
        val manager = context.getSystemService(DevicePolicyManager::class.java)
        if (manager != null && DeviceOwnerGuard.isOwner(context)) {
            runCatching {
                manager.setDeviceOwnerLockScreenInfo(
                    PhoneDiaryAdmin.component(context),
                    FamilyIdentity.lockScreen(iceContact),
                )
            }
        }
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY, false)
            .apply()
    }
}
