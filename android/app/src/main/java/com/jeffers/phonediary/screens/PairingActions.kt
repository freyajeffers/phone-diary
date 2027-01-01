package com.jeffers.phonediary.screens

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.PairingCancelled
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdSecondaryButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The pairing card's two controls: the action that starts an attempt, and the Cancel that
// stops it. They are together because they share one decision -- whether an attempt is in
// flight, and whether it can still be stopped -- and they are in their own file because
// OnboardingScreen.kt is at Detekt's function budget while this is the part with the
// cancel rule in it.
//
// What Cancel may do is decided by PairingRun (and, underneath it, the data module's
// PairingAttempt latch): a cancel is honoured until the server is asked to spend the code,
// and refused after. This file only draws that decision -- it never decides it from state
// of its own, so the button cannot disagree with what the attempt will actually do.

/**
 * The one way the setup screen starts an attempt, for a typed code and a scanned one.
 *
 * Spends [code] through [submitCode] on the IO dispatcher, inside the screen's [run], and
 * reports back through [onState] (and [onPaired] on success). A second call while one is in
 * flight is a no-op -- that is [PairingRun.Holder.start]'s own rule, so a scan racing a tap
 * cannot produce two attempts however the two are wired.
 *
 * @return false when an attempt was already in flight and this one was ignored.
 */
internal fun startPairing(
    context: Context,
    code: String,
    consented: Boolean,
    recoveryOnly: Boolean,
    run: PairingRun.Holder,
    onState: (PairState) -> Unit,
    onPaired: (Enrollment) -> Unit,
): Boolean {
    if (run.active != null) return false
    onState(PairState.Working)
    run.start(
        work = { attempt ->
            withContext(Dispatchers.IO) {
                submitCode(context, code, consented, recoveryOnly, attempt)
            }
        },
        onResult = { outcome ->
            val result =
                outcome.getOrElse { error ->
                    if (error is PairingCancelled) {
                        PairState.Cancelled
                    } else {
                        PairState.Failed(
                            message = ErrorText.forPairing(error),
                            // The dialog's button follows the sentence: Retry only when
                            // trying the same code again is what the sentence advises.
                            retryable = isRetryable(error),
                        )
                    }
                }
            onState(result)
            // Switch screens immediately; waiting for the next launch is what made a
            // successful pairing look like a failure.
            (result as? PairState.Done)?.let { onPaired(it.enrollment) }
        },
    )
    return true
}

/**
 * The pairing action and its Cancel, as one unit.
 *
 * Cancel is drawn only while an attempt is running -- an idle screen has nothing to cancel
 * -- and disabled once the save has begun, because from that point the phone has committed
 * and a cancel would be a promise it cannot keep.
 *
 * @param code the already-validated code to send; null leaves the action disabled.
 * @param consented the app-level agreement, recorded by the pairing call on success.
 */
@Composable
internal fun PairingActions(
    recoveryMode: Boolean,
    enabled: Boolean,
    code: String?,
    consented: Boolean,
    state: PairState,
    run: PairingRun.Holder,
    onState: (PairState) -> Unit,
    onPaired: (Enrollment) -> Unit,
) {
    val context = LocalContext.current
    PdActionFlow {
        PdPrimaryButton(
            label = if (recoveryMode) "Recover this phone now" else "Continue",
            enabled = enabled,
            loading = state is PairState.Working,
            onClick = {
                val toSend = code ?: return@PdPrimaryButton
                startPairing(context, toSend, consented, recoveryMode, run, onState, onPaired)
            },
        )
        if (state is PairState.Working) {
            val active = run.active
            PdSecondaryButton(
                label = "Cancel",
                enabled = active?.canCancel ?: false,
                onClick = {
                    if (active?.cancel() == CancelOutcome.Stopped) onState(PairState.Cancelled)
                },
                modifier =
                    Modifier.semantics {
                        contentDescription = "Cancel this attempt. Nothing on this phone changes."
                    },
            )
        }
    }
}

/**
 * The inline error text for the setup screen's code field, or null when valid / still being typed.
 *
 * Lives beside [PairingActions] because `OnboardingScreen.kt` is at Detekt's function and
 * cyclomatic-complexity budget.
 */
internal fun onboardingCodeErrorText(
    recoveryMode: Boolean,
    refusal: String,
    recoveryCode: String?,
    diagnosisIsProblem: Boolean,
    diagnosisSentence: String,
): String? =
    when {
        refusal.isNotEmpty() -> refusal
        recoveryMode -> if (recoveryCode == null && diagnosisIsProblem) diagnosisSentence else null
        diagnosisIsProblem -> diagnosisSentence
        else -> null
    }

/** Starts pairing/recovery from the IME Done action when consent, config, and code are ready. */
internal fun submitOnboardingIfReady(
    canSubmit: Boolean,
    code: String?,
    context: Context,
    consented: Boolean,
    recoveryMode: Boolean,
    run: PairingRun.Holder,
    onState: (PairState) -> Unit,
    onPaired: (Enrollment) -> Unit,
) {
    if (!canSubmit || code == null) return
    startPairing(
        context = context,
        code = code,
        consented = consented,
        recoveryOnly = recoveryMode,
        run = run,
        onState = onState,
        onPaired = onPaired,
    )
}
