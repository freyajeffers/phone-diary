package com.jeffers.phonediary.screens

import com.jeffers.phonediary.data.PairingAttempt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// The one pairing attempt the setup screen is running, and what Cancel does to it.
//
// It used to be a bare `scope.launch { }` whose result was assigned straight into the
// screen's state, so there was no cancel to offer: the coroutine was owned by
// `rememberCoroutineScope` and nothing in the screen held it. This type holds it, and holds
// the rule that makes a cancel safe -- an attempt can be stopped only until the code has
// been spent, and after that the save wins and the screen is told so.
//
// Kept out of OnboardingScreen.kt on purpose: that file is at Detekt's eleven-function
// budget, and the cancel's decision is arithmetic on a latch that a JVM test can call
// directly rather than a fact that has to be read out of Compose source.

/**
 * What pressing Cancel did.
 *
 * [Stopped] is a cancel that will take effect at the attempt's next checkpoint; [Ignored]
 * is one the save has already overtaken -- the attempt is finishing, and the screen must
 * show its success rather than a cancel it could not honour.
 */
sealed interface CancelOutcome {
    data object Stopped : CancelOutcome

    data object Ignored : CancelOutcome
}

/**
 * One in-flight pairing attempt on the setup screen.
 *
 * [latch] is shared with the work itself (it is what `EnrollmentService.rePair` checks), so
 * the answer to "may this still be cancelled" is decided in one place rather than by the
 * screen racing the save.
 */
class PairingRun(
    private val latch: PairingAttempt,
    private val job: Job,
    private val onStopped: () -> Unit = {},
) {
    /** True while a cancel would still be honoured -- false once the save has begun. */
    val canCancel: Boolean get() = latch.canCancel

    /**
     * Stops the attempt, if it can still be stopped.
     *
     * A cancel before the code is spent marks the latch, which makes the work stop at its
     * next checkpoint, and cancels the coroutine so a suspended network call is abandoned
     * rather than waited out. Once the code is spent the latch refuses the cancel
     * ([PairingAttempt.cancel] returns false) and the job is left alone: cancelling it
     * would abandon a save the server has already committed to.
     */
    fun cancel(): CancelOutcome =
        if (latch.cancel()) {
            job.cancel()
            onStopped()
            CancelOutcome.Stopped
        } else {
            CancelOutcome.Ignored
        }

    /**
     * The screen's stable handle on the attempt in flight.
     *
     * One instance for the life of the screen, because the value the screen remembers must
     * not be replaced on every recomposition; [start] swaps the attempt inside it.
     */
    class Holder(
        private val scope: CoroutineScope,
    ) {
        private var current: PairingRun? = null

        // Which attempt is current, so a finishing job can never clear a newer one.
        private var generation = 0

        /** The attempt a Cancel would act on, or null when nothing is running. */
        val active: PairingRun? get() = current

        /**
         * Runs [work] as a new attempt, unless one is already in flight.
         *
         * [work] receives the attempt's latch -- it must pass it to the pairing call, which
         * is what refuses a cancel after the commit. [onResult] is called at most once,
         * with either the work's value or the failure it threw. A cancelled attempt does
         * not deliver one at all: the screen has already shown the cancel, and its
         * `CancellationException` would overwrite that with an error line.
         */
        fun <T> start(
            work: suspend (PairingAttempt) -> T,
            onResult: (Result<T>) -> Unit,
        ) {
            if (current != null) return
            val mine = ++generation
            val latch = PairingAttempt()
            val holder = this
            val job =
                scope.launch {
                    val outcome = runCatching { work(latch) }
                    if (holder.generation == mine) holder.current = null
                    if (latch.isCancelled) return@launch
                    onResult(outcome)
                }
            current =
                PairingRun(latch, job) {
                    if (holder.generation == mine) holder.current = null
                }
        }
    }

    companion object {
        /** A holder for one screen, remembered across recompositions by the caller. */
        fun holder(scope: CoroutineScope): Holder = Holder(scope)
    }
}
