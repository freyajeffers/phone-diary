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
        mode: ManagedDevicePolicy.EnforcementMode,
        blocked: Boolean,
    ): Enforcement =
        if (
            isOwner &&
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
    ): Boolean {
        // Bound to a local before the null check: `focusSchedule` is a property of a
        // type from another module, so Kotlin cannot smart-cast it in place.
        val schedule = policy.focusSchedule
        return policy.focusLockTask && (schedule == null || isWindowActive(now, schedule))
    }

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
        enabled: Boolean,
        inLockTask: Boolean,
    ): FocusAction =
        when {
            !isOwner -> FocusAction.NONE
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

    /**
     * The block screen's answer, from one policy rule and today's bonuses.
     *
     * A rule's `daily_budget_seconds` is already seconds — `PolicyApplier.rules()` reads it
     * with that name and the guard spends it in that unit. The screen once read it as
     * minutes and multiplied by sixty, so the smallest useful limit, one minute, behaved
     * like a full hour: the screen dismissed itself while the guard, reading the same
     * number correctly, still had the app suspended. A limit is only believable if every
     * surface quoting it agrees on its unit, so the conversion lives here and the rule
     * value passes through untouched.
     */
    fun shouldRemainBlockedForLimit(
        paused: Boolean,
        usedSeconds: Int,
        limitSeconds: Int,
        bonusMinutes: Int,
        floorSeconds: Int,
    ): Boolean =
        shouldRemainBlocked(
            paused = paused,
            usedSeconds = usedSeconds,
            budgetSeconds =
                Allowance.effectiveBudgetSeconds(
                    limitSeconds = limitSeconds,
                    bonusMinutes = bonusMinutes,
                    floorSeconds = floorSeconds,
                ),
        )
}
