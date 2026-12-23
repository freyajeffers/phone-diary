package com.jeffers.phonediary.screens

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
                onState(PairState.Working)
                run.start(
                    work = { attempt ->
                        withContext(Dispatchers.IO) {
                            submitCode(context, toSend, consented, recoveryMode, attempt)
                        }
                    },
                    onResult = { outcome ->
                        val result =
                            outcome.getOrElse { error ->
                                if (error is PairingCancelled) {
                                    PairState.Cancelled
                                } else {
                                    PairState.Failed(ErrorText.forPairing(error))
                                }
                            }
                        onState(result)
                        // Switch screens immediately; waiting for the next launch is what
                        // made a successful pairing look like a failure.
                        (result as? PairState.Done)?.let { onPaired(it.enrollment) }
                    },
                )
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
