package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.ApiError
import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.data.ErrorText
import java.io.IOException

/**
 * Where one ask for more time has got to — all six states the screen can show.
 *
 * The screen used to hold a single nullable string, so "asking", "a parent has it" and
 * "it did not leave" were the same value, and the ask button stayed dead after a failure.
 * That made the sentence `ErrorText.forTimeRequest` writes — *"try again"* — a lie: the
 * one control it told the child to press could not be pressed. The status is a value of
 * its own so the button's state and the line under it cannot disagree.
 *
 * Six states, because the ask has six endings a child can tell apart: nothing asked yet
 * ([Idle]), on its way ([Sending]), waiting in a parent's queue ([Sent]), answered yes
 * ([Approved]), answered no ([Denied]), and it never left ([OfflineError] — offline is a
 * different sentence from a server that refused). [isAssertive] is the WCAG 4.1.3 half of
 * the same fact: an answer that arrived or a request that failed is announced over
 * whatever TalkBack is reading, while progress and a parent's silence wait their turn.
 *
 * The sentence travels with the state rather than being looked up in the composable: a
 * waiting request says one thing in every language, and a failed one says whatever
 * `ErrorText` wrote for that particular failure.
 */
sealed interface AskStatus {
    /** The bold word in front of the message, e.g. "Sent" or "Offline". */
    val statusPrefix: String
        get() =
            when (this) {
                Idle -> ""
                is Sending -> "Sending"
                is Sent -> "Sent"
                is Approved -> "Approved"
                is Denied -> "Not approved"
                is OfflineError -> if (isOffline) "Offline" else "Not sent"
            }

    /** What happened, in the child's words. Empty only when there is nothing to say. */
    val statusMessage: String
        get() =
            when (this) {
                Idle -> ""
                is Sending -> message
                is Sent -> message
                is Approved -> message
                is Denied -> message
                is OfflineError -> message
            }

    /**
     * Whether the child is interrupted with this sentence.
     *
     * A failure is the one state they must hear immediately: the button they pressed did
     * not do what it looked like it did. Everything else is progress or an answer they
     * asked for, which waits for a pause in speech rather than cutting in.
     */
    val isAssertive: Boolean get() = this is OfflineError

    /**
     * Whether another ask may be sent. A failure is worth another try; a request that is
     * already in flight, already in a parent's queue, or already answered is not — the
     * family refuses a second open request for the same app, so offering the button again
     * would only produce a refusal.
     */
    val canSubmit: Boolean get() = this is Idle || this is OfflineError

    /** Nothing has been asked for this block. */
    data object Idle : AskStatus

    /** The request is on its way to the family. */
    data class Sending(
        val message: String = "Asking a parent for $BLOCK_REQUEST_MINUTES more minutes…",
    ) : AskStatus {
        companion object {
            fun forMinutes(minutes: Int): Sending = Sending("Asking a parent for $minutes more minutes…")
        }
    }

    /** The family has it; a parent will answer it in the portal. */
    data class Sent(
        val message: String,
    ) : AskStatus

    /** A parent said yes. Shown for one calm beat before the screen closes. */
    data class Approved(
        val message: String,
    ) : AskStatus

    /** A parent said no (or the request lapsed). Only Close is left, by design. */
    data class Denied(
        val message: String = "A parent couldn't add more time right now.",
    ) : AskStatus

    /**
     * It did not leave. [isOffline] separates a phone with no signal from a server that
     * answered and refused, because those send the child to two different places.
     */
    data class OfflineError(
        val message: String,
        val isOffline: Boolean,
    ) : AskStatus

    companion object {
        /**
         * The status a finished ask produces.
         *
         * A conflict is not a failure: the family already has a request for this app, so
         * the honest status is [Sent] with the sentence that says so. Everything else that
         * did not leave is [OfflineError], classified through [ErrorText.forTimeRequest] so
         * the sentence still ends by saying the limit applies — a refused ask must never
         * read as permission.
         */
        fun fromResult(result: Result<*>): AskStatus =
            result.fold(
                onSuccess = {
                    Sent("A parent will see your request on the family page.")
                },
                onFailure = { error ->
                    when {
                        error is ApiException && error.error == ApiError.CONFLICT_STATE ->
                            Sent(ErrorText.forTimeRequest(error))
                        // ApiException extends IOException, so a server that answered is
                        // checked before the network branch: a rate limit is not a phone
                        // with no signal, and the two sentences send the child to different
                        // places.
                        error is ApiException ->
                            OfflineError(message = ErrorText.forTimeRequest(error), isOffline = false)
                        error is IOException ->
                            OfflineError(message = ErrorText.forTimeRequest(error), isOffline = true)
                        else ->
                            OfflineError(message = ErrorText.forTimeRequest(error), isOffline = false)
                    }
                },
            )
    }
}
