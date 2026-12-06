package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.ErrorText

/**
 * One block screen's whole state: what the guard said, what the child chose, and where the
 * ask has got to.
 *
 * The activity is `singleInstance`, so a second block arrives through `onNewIntent` on the
 * same instance and every value here can outlive the block it describes. [nextBlock] is
 * the reset: it takes the new block's facts and drops the previous block's chip and answer
 * in one assignment, which is why the reset cannot be forgotten one field at a time — the
 * way the counters were, when a re-blocked app kept quoting the first block's figures.
 */
data class BlockSession(
    val request: BlockRequest = BlockRequest(),
    val reason: Int? = null,
    val status: AskStatus = AskStatus.Idle,
) {
    /**
     * A new block on this reused activity. Only the guard's facts for the block survive:
     * the chip, the sentence under the button and the status belong to the block that is
     * gone, and a child should never see the previous app's answer on this app's screen.
     */
    fun nextBlock(request: BlockRequest): BlockSession = BlockSession(request = request)

    /** The child tapped a chip; `null` means they tapped the selected one again. */
    fun withReason(reason: Int?): BlockSession = copy(reason = reason)

    /** The request is on its way. */
    fun asking(sentence: String): BlockSession = copy(status = AskStatus.Asking(sentence))

    /** The family has it. */
    fun asked(sentence: String): BlockSession = copy(status = AskStatus.Waiting(sentence))

    /**
     * The request did not leave. Every failure goes through
     * [ErrorText.forTimeRequest], which classifies the cause and always ends by saying the
     * limit still applies — a failed ask must never read as permission.
     */
    fun failed(error: Throwable?): BlockSession = copy(status = AskStatus.Failed(ErrorText.forTimeRequest(error)))
}
