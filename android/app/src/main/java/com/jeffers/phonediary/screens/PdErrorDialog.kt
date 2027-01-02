package com.jeffers.phonediary.screens

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.ApiError
import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.TextAction
import com.jeffers.phonediary.ui.pdLiveRegion
import java.io.IOException

// Where an error appears, as one component instead of a decision per screen.
//
// The app had three habits for the same event: a line of red text under a button, a banner at
// the top of a page, and a log entry nobody sees. A parent holding a phone at the kitchen
// table cannot tell from that whether the code was spent, whether to type it again, or
// whether something is still running. The rule this file implements is written in
// docs/18-error-surfacing.md:
//
//   * a **blocking failure** -- the attempt is over and stopped what the person was doing --
//     is a dialog with one sentence and one action;
//   * a **field mistake** stays inline beside the field, because the person is still typing
//     and a dialog would have to be dismissed before the fix.
//
// The sentence is never written here. It is the ErrorText sentence for the failure, which
// already names an action ("ask the parent for a fresh one"), and ErrorTextTest holds that
// table to no raw codes and no duplicates.

/**
 * One blocking failure, as a dialog.
 *
 * Accessible by construction rather than by a screen remembering to do it:
 *
 * * `AlertDialog` is a modal window, so focus moves into it on open and back to the control
 *   that opened it on close -- the content behind it cannot be reached while it is up, and
 *   nothing is trapped after it is dismissed. Back, and a tap outside, both dismiss it.
 * * [sentence] is a live region at the failure tone's politeness (assertive), so TalkBack
 *   announces it even though focus lands on the dialog's action rather than on the text.
 * * The action is a [TextAction], which carries the 48dp floor and is labelled with what it
 *   does -- [actionLabel] is "OK" for a failure the person can only acknowledge, "Retry" when
 *   the same attempt can be made again.
 * * The window is hardened like every other dialog in the app: a dialog is a second window,
 *   and the activity's own defences do not reach it (R10-A4-02).
 *
 * There is deliberately no title: the rule is one sentence, and a title would be a second one
 * saying less than [sentence] does.
 *
 * @param sentence the ErrorText sentence. One sentence, not a stack trace and not a code.
 * @param onDismiss called by the action, by back, and by a tap outside; the caller clears the
 *   failure so the screen returns to the state before the attempt.
 * @param actionLabel the one action's label; null is the ordinary acknowledgement.
 * @param onAction what the action does, when it is more than dismissing (a Retry). Null means
 *   the action only dismisses.
 */
@Composable
fun PdErrorDialog(
    sentence: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = modifier,
        properties = secureDialogProperties(),
        text = {
            SecureDialogWindow(onSecurityFailure = onDismiss)
            Text(
                text = sentence,
                modifier =
                    Modifier.semantics {
                        // Assertive: this arrives in answer to something the person just did,
                        // and it is the reason nothing else happened.
                        liveRegion = pdLiveRegion(PdBadgeTone.Bad)
                    },
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextAction(label = actionLabel ?: stringResource(R.string.error_dialog_ok)) {
                if (onAction != null) onAction() else onDismiss()
            }
        },
        dismissButton =
            if (onAction != null) {
                {
                    TextAction(
                        label = stringResource(R.string.error_dialog_dismiss),
                        onClick = onDismiss,
                    )
                }
            } else {
                null
            },
    )
}

/** What a failure's dialog says and offers. */
data class ErrorDialogChoice(
    /** The ErrorText sentence, unchanged. */
    val sentence: String,
    /** The one action's label. */
    val actionLabel: String,
    /** True when the action is Retry, false when it only acknowledges. */
    val retries: Boolean,
)

/**
 * The dialog a pairing attempt's [state] calls for, or null when there is nothing blocking.
 *
 * Only [PairState.Failed] is a dialog: Idle, Working, Cancelled and Done are not failures, and
 * a field mistake never reaches this function at all -- it is the code field's supporting
 * text, drawn beside the field while the person is still typing.
 *
 * The choice is pure so the rule can be asserted without a renderer: the sentence is the
 * state's own (ErrorText's), and Retry is offered only when [isRetryable] says the same
 * attempt can be made again with the same code.
 */
internal fun pairFailure(
    state: PairState,
    code: String?,
): ErrorDialogChoice? {
    val failure = state as? PairState.Failed ?: return null
    val retries = failure.retryable && code != null
    return ErrorDialogChoice(
        sentence = failure.message,
        actionLabel = if (retries) "Retry" else "OK",
        retries = retries,
    )
}

/**
 * Whether a failure is one the same attempt can honestly be made again from, and so offers
 * Retry.
 *
 * The rule follows the sentence ErrorText writes for each case, because the button and the
 * words must not disagree:
 *
 * * **Retryable** -- a rate limit ("Wait a minute, then try again"), an unclassified server
 *   answer or a transport failure ("Check the connection and try again"). Nothing was spent
 *   and the same code may work; a `null` error is the caller having no detail to classify.
 * * **Not retryable** -- a refused code (expired, spent, unknown, wrong shape: the sentence
 *   names the new code to ask for), a session the server will not accept (retrying presents
 *   the same refused credential, and for a refresh token that is what trips reuse detection),
 *   and a conflict (the family state has to change first). Those dialogs say OK and return
 *   the person to the field, where a *different* code is the next step.
 */
fun isRetryable(error: Throwable?): Boolean =
    when (error) {
        null -> true
        is ApiException -> error.error == ApiError.RATE_LIMITED || error.error == ApiError.UNKNOWN
        is IOException -> true
        else -> false
    }
