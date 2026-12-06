package com.jeffers.phonediary.guard

/** How much time one ask requests. Small enough that a parent says yes without thinking twice. */
internal const val BLOCK_REQUEST_MINUTES = 15

/**
 * The child's half of the block screen: the reason they chose and where the ask has got to.
 *
 * One value rather than two fields, because the two are never interesting apart: a reason
 * that is being edited is a reason no request will carry, and a status in flight is a status
 * whose reason has already left. Bundling them is also what makes the reset after a second
 * block one assignment instead of a list of fields — the previous list forgot one, and the
 * screen spent a version quoting the first block's answer.
 *
 * [selectedReason] is a string resource rather than a label: the words are spoken in the
 * phone's language, and the note the parent reads is the label the child actually tapped.
 */
internal data class BlockRequestUiState(
    val selectedReason: Int? = null,
    val status: AskStatus = AskStatus.Idle,
) {
    /** Whether the ask button may be pressed now: the status's own verdict, not the screen's. */
    val canSubmit: Boolean get() = status.canSubmit

    /**
     * Whether the chips are offered. They disappear rather than lock once a request is on
     * its way: a reason that cannot change the thing it is attached to is a control that
     * lies. A failed ask is the exception — the child may want a different reason before
     * trying again, so the chips come back with the button.
     */
    val showsReasonSelector: Boolean get() = canSubmit

    /** The one filled button's word for the current state. */
    val primaryButtonLabel: String
        get() =
            when (status) {
                AskStatus.Idle -> "Ask for $BLOCK_REQUEST_MINUTES more minutes"
                is AskStatus.Sending -> "Sending…"
                is AskStatus.Sent -> "Request sent"
                is AskStatus.Approved -> "Time added"
                is AskStatus.Denied -> "Request answered"
                is AskStatus.OfflineError -> "Try again"
            }

    /** The child tapped a chip; `null` means they tapped the selected one again. */
    fun withReason(reason: Int?): BlockRequestUiState = copy(selectedReason = reason)

    fun withStatus(status: AskStatus): BlockRequestUiState = copy(status = status)
}
