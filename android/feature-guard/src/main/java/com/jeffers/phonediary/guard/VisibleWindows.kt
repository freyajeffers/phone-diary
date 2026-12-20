package com.jeffers.phonediary.guard

/**
 * The apps that are on screen, in the order the window manager stacked them.
 *
 * The guard grew up with one window in mind: the app that just became the focused window is
 * the app the child is using, so it is the app that accrues time and the app a limit can
 * close. Split screen, freeform windows and a foldable's two panes all break that
 * assumption in the same way — a second managed app is visible and usable while the focused
 * window is something else, and the focused-window model never counts it. A child who works
 * out that putting a video in one half and a notes app in the other half makes the video
 * free is not doing anything exotic; Android offers it from the recent-apps button.
 *
 * This file is the decision only. It takes windows reduced to (package, type, layer) so
 * every rule below can be tested without an accessibility service, which matters because
 * the rules are where the bypasses hide.
 */
data class GuardWindow(
    /** The package that owns the window, or null when the window has no root to ask. */
    val packageName: String?,
    /** `AccessibilityWindowInfo.getType()`: 1 is an application window. */
    val type: Int,
    /** `AccessibilityWindowInfo.getLayer()`: higher is nearer the user. */
    val layer: Int,
)

object VisibleWindows {
    /** `AccessibilityWindowInfo.TYPE_APPLICATION`. */
    const val TYPE_APPLICATION: Int = 1

    /**
     * The packages on screen, topmost first, with the excluded ones removed.
     *
     * Only application windows count. An input method, a system window and an accessibility
     * overlay are all `AccessibilityWindowInfo`s and none of them is an app the child chose
     * — counting the keyboard as a visible app would accrue usage against it (or worse,
     * against a managed package that merely shares the window stack).
     *
     * [excluded] is the service's own exemptions — itself, system UI, the launcher and the
     * keyboards it resolves at connect time — so a caller does not have to remember which
     * windows can never be a child's app.
     */
    fun packages(
        windows: List<GuardWindow>,
        excluded: Set<String>,
    ): List<String> =
        windows
            .asSequence()
            .filter { it.type == TYPE_APPLICATION }
            .sortedByDescending { it.layer }
            .mapNotNull { it.packageName?.takeIf { name -> name.isNotBlank() } }
            .filterNot { it in excluded }
            .distinct()
            .toList()

    /** Android publishes Home/PiP/Bubble windows asynchronously; wait one settled frame. */
    const val POST_HOME_RECHECK_DELAY_MILLIS: Long = 300L

    /**
     * The packages on screen that are *not* the focused one.
     *
     * These are the panes the old model could not see. [focused] is passed rather than
     * inferred because the service already knows which package a window-state event was
     * about, and that event is the truth about focus — the top layer can be an overlay that
     * took focus without being an app.
     */
    fun beside(
        windows: List<GuardWindow>,
        focused: String?,
        excluded: Set<String>,
    ): List<String> = packages(windows, excluded).filterNot { it == focused }
}
