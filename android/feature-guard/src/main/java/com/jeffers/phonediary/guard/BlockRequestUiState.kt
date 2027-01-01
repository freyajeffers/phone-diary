package com.jeffers.phonediary.guard

/** Default time one ask requests. Small enough that a parent says yes without thinking twice. */
const val BLOCK_REQUEST_MINUTES = 15

/** The duration presets a child can pick from when asking a parent for time. */
val BLOCK_REQUEST_DURATION_PRESETS = listOf(15, 30, 60)

/**
 * The child's half of the block screen: the reason they chose, how much time they asked for,
 * where the ask has got to, and whether a manual approval check is currently in flight.
 *
 * One value rather than separate fields, because they are never interesting apart: a reason or
 * duration that is being edited belongs to a request that has not left yet, and a status in
 * flight is a status whose reason and duration have already left. Bundling them is also what
 * makes the reset after a second block one assignment instead of a list of fields — the
 * previous list forgot one, and the screen spent a version quoting the first block's answer.
 *
 * [selectedReason] is a string resource rather than a label: the words are spoken in the
 * phone's language, and the note the parent reads is the label the child actually tapped.
 */
data class BlockRequestUiState(
    val selectedReason: Int? = null,
    val selectedMinutes: Int = BLOCK_REQUEST_MINUTES,
    val status: AskStatus = AskStatus.Idle,
    val isCheckingApproval: Boolean = false,
) {
    /** Whether the ask button may be pressed now: the status's own verdict, not the screen's. */
    val canSubmit: Boolean get() = status.canSubmit

    /**
     * Whether the chips are offered. They disappear rather than lock once a request is on
     * its way: a reason or duration that cannot change the thing it is attached to is a control
     * that lies. A failed ask is the exception — the child may want a different reason or
     * duration before trying again, so the chips come back with the button.
     */
    val showsReasonSelector: Boolean get() = canSubmit

    /** The one filled button's word for the current state. */
    val primaryButtonLabel: String
        get() =
            when (status) {
                AskStatus.Idle -> "Ask for $selectedMinutes more minutes"
                is AskStatus.Sending -> "Sending…"
                is AskStatus.Sent -> "Request sent"
                is AskStatus.Approved -> "Time added"
                is AskStatus.Denied -> "Request answered"
                is AskStatus.OfflineError -> "Try again"
            }

    /** The child tapped a chip; `null` means they tapped the selected one again. */
    fun withReason(reason: Int?): BlockRequestUiState = copy(selectedReason = reason)

    /** The child tapped one of the duration presets. */
    fun withMinutes(minutes: Int): BlockRequestUiState =
        copy(selectedMinutes = if (minutes in BLOCK_REQUEST_DURATION_PRESETS) minutes else selectedMinutes)

    fun withStatus(status: AskStatus): BlockRequestUiState = copy(status = status)

    fun withCheckingApproval(checking: Boolean): BlockRequestUiState = copy(isCheckingApproval = checking)
}
