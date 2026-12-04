package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.ManagedDevicePolicy
import java.time.ZonedDateTime

/** Pure runtime choices shared by managed enforcement and the activity lifecycle. */
object DeviceOwnerRuntimePolicy {
    enum class Enforcement {
        OVERLAY,
        NATIVE_SUSPEND,
    }

    fun enforcement(
        isOwner: Boolean,
        phase1Verified: Boolean,
        mode: ManagedDevicePolicy.EnforcementMode,
        blocked: Boolean,
    ): Enforcement =
        if (
            isOwner &&
            phase1Verified &&
            mode in
            setOf(
                ManagedDevicePolicy.EnforcementMode.SUSPEND,
                ManagedDevicePolicy.EnforcementMode.HYBRID,
            ) &&
            blocked
        ) {
            Enforcement.NATIVE_SUSPEND
        } else {
            Enforcement.OVERLAY
        }

    fun shouldClearNativeSuspension(
        paused: Boolean,
        bedtimeActive: Boolean,
        overBudget: Boolean,
    ): Boolean = !paused && !bedtimeActive && !overBudget

    fun isWindowActive(
        now: ZonedDateTime,
        window: ManagedDevicePolicy.DailyWindow,
    ): Boolean = ScheduleEvaluator.isActive(now, window.start, window.end)

    fun focusIsActive(
        now: ZonedDateTime,
        policy: ManagedDevicePolicy,
    ): Boolean =
        policy.focusLockTask &&
            (policy.focusSchedule == null || isWindowActive(now, policy.focusSchedule))

    fun applyFocusCommand(
        command: String?,
        policyAction: FocusAction,
    ): FocusAction = if (command == "exit") FocusAction.EXIT else policyAction

    enum class FocusAction {
        NONE,
        ENTER,
        EXIT,
    }

    fun focusAction(
        isOwner: Boolean,
        phase1Verified: Boolean,
        enabled: Boolean,
        inLockTask: Boolean,
    ): FocusAction =
        when {
            !isOwner || !phase1Verified -> FocusAction.NONE
            enabled && !inLockTask -> FocusAction.ENTER
            !enabled && inLockTask -> FocusAction.EXIT
            else -> FocusAction.NONE
        }
}

/** The pause screen must not disappear while a native or overlay block remains active. */
object BlockReleasePolicy {
    fun shouldRemainBlocked(
        paused: Boolean,
        usedSeconds: Int,
        budgetSeconds: Int,
    ): Boolean = paused || usedSeconds >= budgetSeconds
}
