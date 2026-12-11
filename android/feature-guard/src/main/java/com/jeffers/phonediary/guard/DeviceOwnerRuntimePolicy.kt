package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.GeofencePlace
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
    ): Boolean = focusIsActive(now, policy, place = null, override = ManualOverride.NONE)

    /**
     * Whether Focus Mode is running, with what the policy alone cannot know.
     *
     * Three things can change the answer: today's calendar exception, the profile for the
     * place the phone is in, and a one-tap override a parent pressed this morning. All
     * three are inputs here rather than lookups, so the same function serves the Activity
     * lifecycle, the boundary alarm and the guard.
     *
     * A study session is focus too: it is a bounded window with its own allowlist, and a
     * child inside one must not find themselves outside Lock Task because the weekly
     * schedule says the school day ended.
     */
    fun focusIsActive(
        now: ZonedDateTime,
        policy: ManagedDevicePolicy,
        place: GeofencePlace?,
        override: ManualOverride,
    ): Boolean {
        val plan = DayPlan.resolve(now, policy, place, override)
        if (DayPlan.focusActive(now, plan)) return true
        return StudyPresetComposer.active(now, policy) != null
    }

    /** The allowlist that applies now: a study session's tools, else the day's focus set. */
    fun focusPackages(
        now: ZonedDateTime,
        policy: ManagedDevicePolicy,
        place: GeofencePlace?,
        override: ManualOverride,
    ): Set<String> {
        val session = StudyPresetComposer.active(now, policy)
        if (session != null) return session.allow
        return DayPlan.resolve(now, policy, place, override).focusPackages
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
