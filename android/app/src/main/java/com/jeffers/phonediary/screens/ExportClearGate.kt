package com.jeffers.phonediary.screens

/**
 * A single-use gate for the destructive export confirmation.
 *
 * The dialog can receive two taps before the first tap's recomposition removes it. Keeping the
 * transition separate from Compose state makes the second tap a no-op, while [reset] only
 * re-arms a failed or cancelled picker attempt; a completed export stays closed.
 */
internal class ExportClearGate {
    private enum class Stage {
        Ready,
        DialogOpen,
        Started,
    }

    private var stage = Stage.Ready

    val isDialogOpen: Boolean
        get() = stage == Stage.DialogOpen

    val isStarted: Boolean
        get() = stage == Stage.Started

    @Synchronized
    fun open(): Boolean {
        if (stage != Stage.Ready) return false
        stage = Stage.DialogOpen
        return true
    }

    @Synchronized
    fun cancel(): Boolean {
        if (stage != Stage.DialogOpen) return false
        stage = Stage.Ready
        return true
    }

    @Synchronized
    fun confirm(): Boolean {
        if (stage != Stage.DialogOpen) return false
        stage = Stage.Started
        return true
    }

    @Synchronized
    fun reset(): Boolean {
        if (stage != Stage.Started) return false
        stage = Stage.Ready
        return true
    }
}
