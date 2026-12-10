package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.guard.StudyPresetComposer
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Applies a study window: the allowlist, the camera, and the exit.
 *
 * A study preset is not a new enforcement mechanism. It is Focus Mode with a shorter
 * allowlist and, optionally, the camera switched off — both of which are one Device Policy
 * Manager call each. What this object adds is *reversal*: every reconcile recomputes the
 * window from the clock, so a session that ended (or a policy that removed the preset)
 * restores the camera in the same pass that stops the session. Nothing here trusts a
 * previous run to remember to undo itself.
 */
object StudySessionController {
    /**
     * Bring the platform into line with the clock.
     *
     * Returns the session that is running, or null when none is. The caller uses the
     * return value only to decide whether to re-arm an alarm; the platform effects have
     * already happened.
     */
    fun reconcile(
        context: Context,
        policy: ManagedDevicePolicy? = loadPolicy(context),
        now: ZonedDateTime = now(context),
    ): com.jeffers.phonediary.guard.StudyWindow? {
        if (policy == null || !DeviceOwnerGuard.isOwner(context)) return null
        val window = StudyPresetComposer.active(now, policy)
        applyCamera(context, window?.cameraPaused == true)
        val allow = window?.allow ?: policy.focusPackages
        if (policy.focusLockTask || window != null) {
            DeviceOwnerFocusController.apply(context, allow, DeviceOwnerPolicyController.emergencyPackages(context))
        }
        return window
    }

    /** Where a running or upcoming session ends, so the coordinator can wake for it. */
    fun endBoundary(
        context: Context,
        policy: ManagedDevicePolicy,
    ): ZonedDateTime? = StudyPresetComposer.endsWithin(now(context), policy)

    private fun applyCamera(
        context: Context,
        disabled: Boolean,
    ) {
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = PhoneDiaryAdmin.component(context)
        val current = runCatching { manager.getCameraDisabled(admin) }.getOrDefault(false)
        if (current == disabled) return
        val applied = runCatching { manager.setCameraDisabled(admin, disabled) }.isSuccess
        if (!applied) {
            CaptureLog.forContext(context).record("STUDY_CAMERA_FAILED", disabled.toString())
            return
        }
        CaptureLog.forContext(context).record(
            if (disabled) "STUDY_CAMERA_PAUSED" else "STUDY_CAMERA_RESTORED",
            "study window",
        )
    }

    private fun now(context: Context): ZonedDateTime {
        val millis = PauseStore(context).clock().nowMillis()
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
    }

    private fun loadPolicy(context: Context): ManagedDevicePolicy? {
        val stored = PolicyStore(context).load() ?: return null
        return ManagedDevicePolicy.fromBody(stored.body)
    }
}
