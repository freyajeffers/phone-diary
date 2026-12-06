package com.jeffers.phonediary.guard

/**
 * Where one ask for more time has got to.
 *
 * The screen used to hold a single nullable string, so "asking", "a parent has it" and
 * "it did not leave" were the same value, and the ask button stayed dead after a failure.
 * That made the sentence `ErrorText.forTimeRequest` writes — *"try again"* — a lie: the
 * one control it told the child to press could not be pressed. The status is a value of
 * its own so the button's state and the line under it cannot disagree.
 *
 * The sentence travels with the state rather than being looked up in the composable: a
 * waiting request says one thing in every language, and a failed one says whatever
 * `ErrorText` wrote for that particular failure.
 */
sealed interface AskStatus {
    /** The line under the ask button, or null when there is nothing to say. */
    val sentence: String? get() = null

    /**
     * Whether another ask may be sent. A failure is worth another try; a request that is
     * already in flight, or already in a parent's queue, is not — the family refuses a
     * second open request for the same app, so offering the button again would only
     * produce a refusal.
     */
    val canAsk: Boolean get() = this is Idle || this is Failed

    /** Nothing has been asked for this block. */
    data object Idle : AskStatus

    /** The request is on its way to the family. */
    data class Asking(
        override val sentence: String,
    ) : AskStatus

    /** The family has it; a parent will answer it in the portal. */
    data class Waiting(
        override val sentence: String,
    ) : AskStatus

    /** It did not leave. [sentence] says why, and what the limit is doing meanwhile. */
    data class Failed(
        override val sentence: String,
    ) : AskStatus
}
