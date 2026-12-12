package com.jeffers.phonediary.apps

import com.jeffers.phonediary.data.ManagedDevicePolicy

/**
 * Whether a newly installed app should wait for a parent, decided without Android.
 *
 * The rule is deliberately narrow. A phone that suspends every new package would break
 * itself: a keyboard update, a launcher replacement or the system's own webview arrives
 * through the same broadcast. Only an app a person could *open* is a candidate, and even
 * then the roles the phone depends on — home, input method, dialer — are never candidates,
 * because a suspended keyboard is a phone nobody can type on.
 *
 * The split from the platform call is what makes the matrix testable on the JVM: [decide]
 * takes primitives, `QuarantineController` asks Android for them.
 */
object Quarantine {
    /** Why a package was left alone, or that it is waiting. The words are for the log. */
    enum class Verdict {
        WAIT,
        APPROVED,
        MANAGED_OFF,
        SELF,
        SYSTEM,
        NOT_LAUNCHABLE,
        HOME,
        INPUT_METHOD,
        DIALER,
    }

    data class Decision(
        val verdict: Verdict,
        val quarantine: Boolean,
    )

    /**
     * @param hasBudgetRule a package named in the policy's limits; naming an app there is a
     *   parent saying "this one belongs on the phone", even with a zero-minute budget.
     */
    fun decide(
        packageName: String,
        selfPackage: String,
        isSystem: Boolean,
        isLaunchable: Boolean,
        isHome: Boolean,
        isInputMethod: Boolean,
        isDialer: Boolean,
        policy: ManagedDevicePolicy,
        hasBudgetRule: Boolean,
    ): Decision {
        val approved = packageName in policy.quarantine.approved
        return when {
            packageName == selfPackage -> Decision(Verdict.SELF, false)
            isSystem -> Decision(Verdict.SYSTEM, false)
            !isLaunchable -> Decision(Verdict.NOT_LAUNCHABLE, false)
            isHome -> Decision(Verdict.HOME, false)
            isInputMethod -> Decision(Verdict.INPUT_METHOD, false)
            isDialer -> Decision(Verdict.DIALER, false)
            !policy.quarantine.enabled -> Decision(Verdict.MANAGED_OFF, false)
            approved || hasBudgetRule -> Decision(Verdict.APPROVED, false)
            else -> Decision(Verdict.WAIT, true)
        }
    }
}
