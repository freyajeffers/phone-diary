package com.jeffers.phonediary.guard

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.security.BootCount
import com.jeffers.phonediary.security.BreakGlass
import com.jeffers.phonediary.security.BreakGlassState
import com.jeffers.phonediary.security.BreakGlassStore
import com.jeffers.phonediary.security.BreakGlassVerdict
import com.jeffers.phonediary.ui.PdLiveStatusText
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.R
import com.jeffers.phonediary.ui.minimumTouchTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One calm beat after an accepted code, so the child sees why the screen is closing. */
private const val REDEEM_DISMISS_DELAY_MS = 1_200L

/**
 * The one thing the block screen cannot do for itself: take a code from a parent who is
 * standing right there with no working connection.
 *
 * State and behaviour, not drawing, so the words can be reasoned about without a device:
 * the composable below reads [code], [message] and [busy] and nothing else. Every verdict
 * from [BreakGlass.verify] lands as a sentence — a wrong code, a spent code and a lockout
 * are three different things to the person typing, and collapsing them into "invalid"
 * would teach a parent that the feature is broken.
 *
 * A code never leaves this phone: there is no network call on this path at all, because
 * the whole point is that the server is unreachable.
 */
class BreakGlassEntry(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onRedeemed: () -> Unit,
) {
    var code by mutableStateOf("")
        private set

    /** The sentence under the field, or null while there is nothing to say. */
    var message by mutableStateOf<String?>(null)
        private set

    var busy by mutableStateOf(false)
        private set

    /** True after a code is redeemed while a screen reader is active, awaiting explicit Continue. */
    var awaitingManualDismiss by mutableStateOf(false)
        private set

    /** Optional test hook replacing offline verification and redemption I/O. */
    @VisibleForTesting
    var attemptOverride: ((String, String) -> Pair<Boolean, String>)? = null

    /** Digits only, capped at eight: a parent reads "1234 5678" and the space is not a typo. */
    fun onCodeChange(value: String) {
        code = BreakGlass.digitsOnly(value)
        message = null
    }

    /** Completes dismissal after a screen-reader user activates Continue. */
    fun confirmDismiss() {
        if (!awaitingManualDismiss) return
        awaitingManualDismiss = false
        onRedeemed()
    }

    /** Clears pending manual dismissal when the host activity is reused for a new block. */
    internal fun clearManualDismiss() {
        awaitingManualDismiss = false
    }

    /** Verifies [code] offline and applies the action it names. */
    fun redeem(packageName: String) {
        if (busy) return
        val typed = code
        if (typed.length != BreakGlass.DIGITS) {
            message = context.getString(R.string.break_glass_wrong)
            return
        }
        busy = true
        message = null
        scope.launch {
            val outcome =
                withContext(Dispatchers.IO) {
                    attemptOverride?.invoke(typed, packageName)?.let { (redeemed, sentence) ->
                        Outcome(redeemed, sentence)
                    } ?: attempt(typed, packageName)
                }
            busy = false
            code = ""
            message = outcome.sentence
            if (outcome.redeemed) {
                if (isScreenReaderActive(context)) {
                    awaitingManualDismiss = true
                } else {
                    delay(REDEEM_DISMISS_DELAY_MS)
                    onRedeemed()
                }
            }
        }
    }

    private fun attempt(
        typed: String,
        packageName: String,
    ): Outcome {
        val store = BreakGlassStore(context)
        val seed = store.seed()
        val deviceId = DeviceStore(context).load()?.deviceId
        if (seed == null || deviceId == null) {
            return Outcome(false, context.getString(R.string.break_glass_not_set_up))
        }
        if (!store.isRegistered()) {
            // The seed exists but the server has no copy, so no code can be minted for it
            // yet. Saying "wrong code" here would send a parent hunting for a typo.
            return Outcome(false, context.getString(R.string.break_glass_not_set_up))
        }

        val verdict =
            BreakGlass.verify(
                typed = typed,
                seed = seed,
                deviceId = deviceId,
                scopes = BreakGlass.ATTEMPTED_SCOPES,
                state = store.state(),
                wallMillis = System.currentTimeMillis(),
                nowElapsedMillis = SystemClock.elapsedRealtime(),
                // The lockout is filed under the boot it was armed on: elapsedRealtime
                // restarts at every reboot, so a deadline from an earlier boot says nothing
                // about this one (R12-CR-07).
                nowBootCount = BootCount.read(context),
            )
        // The record lands before the effect. If this write fails the code is not spent here,
        // so a crash cannot turn one accepted code into two accepted blocks (R12-CR-09).
        val recorded = store.saveState(stateOf(verdict))
        return when (verdict) {
            is BreakGlassVerdict.Accepted ->
                if (recorded) {
                    apply(typed, verdict, packageName)
                } else {
                    Outcome(false, context.getString(R.string.break_glass_not_recorded))
                }
            is BreakGlassVerdict.Replayed -> Outcome(false, context.getString(R.string.break_glass_replayed))
            is BreakGlassVerdict.WrongCode -> Outcome(false, context.getString(R.string.break_glass_wrong))
            is BreakGlassVerdict.Locked -> Outcome(false, lockedSentence(verdict.remainingMillis))
        }
    }

    private fun stateOf(verdict: BreakGlassVerdict) =
        when (verdict) {
            is BreakGlassVerdict.Accepted -> verdict.state
            is BreakGlassVerdict.Replayed -> verdict.state
            is BreakGlassVerdict.WrongCode -> verdict.state
            is BreakGlassVerdict.Locked -> verdict.state
        }

    private fun apply(
        typed: String,
        verdict: BreakGlassVerdict.Accepted,
        packageName: String,
    ): Outcome {
        val redeemer =
            BreakGlassRedeemer(
                actions = DeviceBreakGlassActions(context),
                record = breakGlassRecorder(context),
                // The verdict the screen already acted on, re-presented as the gate's answer.
                // The redeemer checks it is Accepted and that it names the scope it is
                // applying, so no effect can be reached with a name alone: the accepted
                // digits have to be the ones being redeemed, in this call.
                verify = { candidate ->
                    if (candidate == typed) verdict else BreakGlassVerdict.WrongCode(BreakGlassState())
                },
            )
        val outcome =
            runCatching { redeemer.apply(typed, verdict.scope, packageName) }
                .onFailure { error -> Log.w("PD_BREAKGLASS", "redeeming ${verdict.scope} failed", error) }
                .getOrDefault(BreakGlassOutcome.UNAVAILABLE)
        return when (outcome) {
            // A real code for a scope this screen will never perform: the digits were right,
            // and the sentence says so rather than telling a parent she mistyped (R12-A8-07).
            BreakGlassOutcome.PORTAL_ONLY -> Outcome(false, context.getString(R.string.break_glass_unenroll))
            BreakGlassOutcome.UNAVAILABLE -> Outcome(false, context.getString(R.string.break_glass_unavailable))
            BreakGlassOutcome.APPLIED -> Outcome(true, context.getString(sentenceFor(verdict.scope)))
        }
    }

    private fun sentenceFor(scope: String): Int =
        when (scope) {
            "bonus_30m" -> R.string.break_glass_bonus
            "dns_pause_15m" -> R.string.break_glass_pause
            else -> R.string.break_glass_release
        }

    /** Below two minutes a whole-minute sentence would read "1 minutes", so say "a moment". */
    private fun lockedSentence(remainingMillis: Long): String {
        if (remainingMillis < 120_000L) return context.getString(R.string.break_glass_locked_short)
        val minutes = ((remainingMillis + 59_999L) / 60_000L).toInt()
        return context.getString(R.string.break_glass_locked, minutes)
    }

    /** What one attempt did, and what to tell the person who typed it. */
    private data class Outcome(
        val redeemed: Boolean,
        val sentence: String,
    )
}

/**
 * The footer under the block screen's own column.
 *
 * Collapsed until someone asks for it: the child's path is "ask a parent", and a code
 * field on show at all times would read as a second, easier door. Open, it is one field
 * and one button on the same 48dp floor as everything else, and the sentence that follows
 * a failure is announced politely rather than shouted.
 */
@Composable
fun BreakGlassFooter(
    entry: BreakGlassEntry,
    onRedeem: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = PhoneDiarySpacing.Xl, vertical = PhoneDiarySpacing.Md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (!open && !entry.awaitingManualDismiss) {
            PdSecondaryButton(
                label = stringResource(R.string.break_glass_open),
                modifier = Modifier.fillMaxWidth(),
                onClick = { open = true },
            )
            return@Column
        }

        if (entry.awaitingManualDismiss) {
            entry.message?.let { sentence ->
                PdLiveStatusText(
                    text = sentence,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = PhoneDiarySpacing.Sm),
                )
            }
            PdPrimaryButton(
                label = stringResource(R.string.block_continue),
                modifier = Modifier.fillMaxWidth(),
                onClick = entry::confirmDismiss,
            )
            return@Column
        }

        OutlinedTextField(
            value = entry.code,
            onValueChange = entry::onCodeChange,
            label = { Text(stringResource(R.string.break_glass_hint)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .minimumTouchTarget(),
        )

        PdPrimaryButton(
            label = stringResource(R.string.break_glass_apply),
            modifier = Modifier.fillMaxWidth().padding(top = PhoneDiarySpacing.Md),
            enabled = !entry.busy && entry.code.length == BreakGlass.DIGITS,
            loading = entry.busy,
            onClick = onRedeem,
        )

        entry.message?.let { sentence ->
            PdLiveStatusText(
                text = sentence,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(top = PhoneDiarySpacing.Sm),
            )
        }
    }
}
