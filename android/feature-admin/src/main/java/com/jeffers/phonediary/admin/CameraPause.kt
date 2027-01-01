package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.guard.DeviceOwnerRuntimePolicy
import java.time.ZonedDateTime

/**
 * The camera, switched off for the hours the family already calls bedtime.
 *
 * Why this shape: a camera is the one control a parent asks for after the fact — "she is
 * eleven, she should not be able to film at 2am" — and it is also the control that most
 * often belongs to somebody else's event. So it is bound to the bedtime the family already
 * published rather than to a second schedule: a phone has one night, and a second window
 * could disagree with the first about when it starts.
 *
 * Two consequences follow, and both are deliberate:
 *  - With no bedtime, this switch does nothing. A camera lock with no window to put it in
 *    would be off forever, which is a restriction dressed as a setting.
 *  - The window is applied at the boundary the bedtime enforcement already schedules, so
 *    the camera opens when the night ends even if the phone has not spoken to the server for
 *    a week.
 *
 * The decision is a pure function of policy and clock ([shouldDisable]) so every case —
 * overnight windows, a missing bedtime, the switch off — is a unit test rather than a
 * provisioned handset.
 */
object CameraPause {
    /** Should the camera be off at this instant? */
    fun shouldDisable(
        policy: ManagedDevicePolicy,
        now: ZonedDateTime,
    ): Boolean {
        if (!policy.cameraDuringBedtime) return false
        val bedtime = policy.bedtimeFor(now.dayOfWeek) ?: return false
        return DeviceOwnerRuntimePolicy.isWindowActive(now, bedtime)
    }

    /**
     * Bring the camera in line with the clock and say so when it moved.
     *
     * Returns false when the platform would not read back what was written — an OEM image
     * that ignores `setCameraDisabled` must be visible rather than silent — but a failure is
     * never a reason to fail the whole policy: losing every other control over the camera
     * would be a worse trade than losing one.
     */
    fun sync(
        context: Context,
        policy: ManagedDevicePolicy,
        now: ZonedDateTime = ZonedDateTime.now(),
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val wanted = shouldDisable(policy, now)
        val previous = runCatching { manager.getCameraDisabled(admin) }.getOrNull()
        val applied = runCatching { manager.setCameraDisabled(admin, wanted) }.isSuccess
        val current = runCatching { manager.getCameraDisabled(admin) }.getOrNull()
        if (!applied || current != wanted) return false
        if (previous != wanted) {
            CaptureLog.forContext(context).record(
                if (wanted) "CAMERA_BEDTIME_OFF" else "CAMERA_BEDTIME_ON",
                if (wanted) {
                    "Camera switched off for bedtime"
                } else {
                    "Camera switched back on after bedtime"
                },
            )
        }
        return true
    }

    /**
     * Put the camera back before ownership is given up.
     *
     * Called from offboarding, where `setCameraDisabled` is the last call that can reach it:
     * after `clearDeviceOwnerApp()` the phone keeps whatever state it was left in.
     */
    fun release(context: Context): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return true
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val applied = runCatching { manager.setCameraDisabled(admin, false) }.isSuccess
        return applied && runCatching { manager.getCameraDisabled(admin) }.getOrNull() == false
    }
}
