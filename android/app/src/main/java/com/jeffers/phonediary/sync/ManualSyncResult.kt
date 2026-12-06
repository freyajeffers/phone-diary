package com.jeffers.phonediary.sync

import com.jeffers.phonediary.data.SyncProblem

/**
 * What an explicit check-in did, in a sentence this phone's owner can read.
 *
 * Deliberately about the action rather than the diary: the status sentence above the button
 * already describes what is being recorded. This is the receipt for the tap, and it must not
 * call a refused or delayed pass a success — that is exactly the failure the setup screen was
 * rewritten to remove, when a phone whose family had been deleted went on saying "this phone
 * is set up" while every packet was refused.
 */
enum class ManualSyncResult {
    CHECKED_IN,
    REFUSED,
    TRY_AGAIN,
    ;

    fun sentence(): String =
        when (this) {
            CHECKED_IN -> "Checked in just now."
            // Both blocking problems — the device row is gone, or the sign-in cannot be
            // refreshed — are fixed by typing a new pairing code, and by nothing else.
            REFUSED -> "The check-in was refused. This phone has to be paired again."
            // A network failure or a retryable server answer. The periodic worker is still
            // scheduled, so the true reassurance is that it keeps trying, not that it will
            // succeed on any particular schedule.
            TRY_AGAIN -> "Could not check in just now. The phone keeps trying on its own."
        }

    companion object {
        /**
         * @param completed true when the pass ran to its end, false when it asked to be
         *   retried — which is what a network failure looks like from the caller's side
         * @param problem the refusal the pass recorded, or "" when it recorded none. A
         *   blocking problem wins over [completed]: the device-unknown path records the
         *   problem and then returns success, because retrying a row the server does not
         *   have is pointless. "It finished" is not "it worked".
         */
        fun of(
            completed: Boolean,
            problem: String,
        ): ManualSyncResult =
            when {
                SyncProblem.isBlocking(problem) -> REFUSED
                completed -> CHECKED_IN
                else -> TRY_AGAIN
            }
    }
}
