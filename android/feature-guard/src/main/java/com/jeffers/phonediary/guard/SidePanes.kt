package com.jeffers.phonediary.guard

/**
 * The panes beside the focused app: split screen, freeform windows, a second display.
 *
 * The guard's original model was "the app that just became focused is the app in use", and on
 * a phone with one window that is true. A split screen breaks it in the direction that
 * matters: the other half is visible and usable while focus is elsewhere, so it accrued no
 * time and no limit could close it. A child who works out that a video in one half is free
 * while they type in the other is not doing anything exotic — Android offers the split from
 * the recent-apps button.
 *
 * This class owns only the bookkeeping for those panes: which ones are on screen, how long
 * each has been there, and when one disappears. What a second of a pane *means* — the ledger,
 * the diary row, the block screen — is injected as callbacks, because this is the part of the
 * guard that a JVM test can drive without an accessibility service.
 *
 * Two rules the callers rely on:
 *
 * - a pane is only counted while it is on screen; a pane that is gone is closed in the same
 *   pass, so nothing accrues for an app nobody can see;
 * - `accrue` never writes a diary row, `closeAll` always does. A minute spent in a pane is
 *   one row at the end, not one per tick — the same promise the focused window keeps.
 */
class SidePanes(
    /** The packages on screen that are not the focused one, topmost first. */
    private val onScreen: () -> List<String>,
    /** Recorded once when a pane first appears, so its eventual end has a start. */
    private val onOpened: (String) -> Unit,
    /** Seconds accumulated for a pane, and whether the closing row should be written. */
    private val onAccrue: (String, UsageWindow, Boolean) -> Unit,
    /** Re-checks one pane's limit. */
    private val onEnforce: (String) -> Unit,
) {
    private val panes = linkedMapOf<String, UsageWindow>()

    /**
     * Starts, flushes and closes panes so the tracked set matches the screen.
     *
     * [eligible] decides whether a pane is worth watching at all — the service's answer is
     * [PaneScope.watch], which is "a rule names it, or a pause covers every app", and never
     * "usage is being collected" — and is asked per pane rather than once, because a policy
     * can change between two window events.
     *
     * Ending a pane writes its row when [emitEndedEvents] is set. It is false on the budget
     * tick, where a pane that is still on screen must not produce a row every minute. The
     * panes are accrued first and their limits re-checked last, so a tick that finds a pane
     * over budget blocks it rather than waiting for the next window change.
     */
    fun reconcile(
        focused: String?,
        eligible: (String) -> Boolean,
        nowElapsedMillis: Long,
        emitEndedEvents: Boolean,
    ) {
        // Accrue what is already tracked before the set changes, so a pane that is about to
        // disappear is credited for its last interval.
        panes.values.forEach { window -> onAccrue(window.packageName, window, false) }

        val onScreenWindows = onScreen()
        if (onScreenWindows.isEmpty() && panes.isEmpty()) return

        val visible =
            if (onScreenWindows.isEmpty()) {
                emptyList()
            } else {
                onScreenWindows.filter { it != focused && eligible(it) }
            }
        val keep = visible.toSet()

        visible.forEach { pkg ->
            if (panes.containsKey(pkg)) return@forEach
            panes[pkg] = UsageWindow(pkg, nowElapsedMillis)
            onOpened(pkg)
        }

        (panes.keys - keep).forEach { pkg ->
            panes.remove(pkg)?.let { window -> onAccrue(pkg, window, emitEndedEvents) }
        }

        enforce()
    }

    /** Re-checks each live pane's limit. */
    private fun enforce() {
        panes.keys.toList().forEach { pkg -> onEnforce(pkg) }
    }

    /**
     * The screen went dark, the service is going away, or nothing is visible: close every
     * pane and write the rows.
     */
    fun closeAll() {
        panes.keys.toList().forEach { pkg ->
            panes.remove(pkg)?.let { window -> onAccrue(pkg, window, true) }
        }
    }

    /** The soonest of the panes' deadlines, or null when none has one. */
    fun soonestDeadline(delayFor: (String) -> Long): Long? = panes.keys.minOfOrNull(delayFor)
}
