package com.jeffers.phonediary.guard

/**
 * Which of the windows beside the focused app the guard has to watch at all.
 *
 * The guard used to answer this with "usage is collected and the app has a rule", and that
 * one word — `usage` — silently switched off enforcement. A family that paused the phone, or
 * set a bedtime, or set a limit, without collecting usage got a split screen in which the
 * second half never went through [AppGuardService.enforce]: no pause, no bedtime, no limit.
 * The audit's phrasing is exact: the app was counted only when it was being *reported*, so
 * being *blocked* was conditional on being measured.
 *
 * The two questions are separate, and this answers the first:
 *
 *  - **must the guard watch it** — a rule names it (a limit, a bedtime, an always-blocked
 *    app), or a pause that covers unmanaged apps (`PauseScope.ALL`) is running. Nothing to
 *    do with consent.
 *  - **may the guard record it** — usage collection. [SidePanes] accrues into the local
 *    ledger, which is enforcement state and never leaves the phone; the diary rows it writes
 *    stay gated on `usage` where they always were.
 *
 * Exempt packages (the launcher, the keyboard, system UI, this app) are never watched:
 * blocking the way back to a usable phone is not enforcement, and a pane cannot be the home
 * screen in any case.
 */
object PaneScope {
    /**
     * @param managed the packages a family rule names.
     * @param exempt launcher, dialer-side plumbing, keyboards, system UI, this app.
     * @param pauseCoversUnmanaged true when a pause is active *and* its scope is every app —
     *   the one case where a package with no rule can still be blocked.
     */
    fun watch(
        packageName: String,
        managed: Set<String>,
        exempt: Set<String>,
        pauseCoversUnmanaged: Boolean,
    ): Boolean {
        if (packageName.isBlank()) return false
        if (packageName in exempt) return false
        return packageName in managed || pauseCoversUnmanaged
    }
}
