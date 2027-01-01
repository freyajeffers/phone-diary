package com.jeffers.phonediary.screens

// Everything the setup screen does: the disclosure it asks for, the consent tick, the code
// field, and the call that pairs the phone.
//
// It was a public composable in MainActivity.kt, and the activity could not keep it: the
// activity has a detekt budget of eleven functions and a screen has its own. Moving the
// screen out is what let the activity come back to being a lifecycle host, and moving
// `pairDevice` with it is not a convenience — Kotlin's `private` is file-scoped, so the
// pairing action and the screen that calls it have to share a file.
//
// The screen holds the four pieces of UI state a parent can change — the tick, the code, the
// transfer note, the pairing result — and reports the one thing that leaves it, the
// enrollment, up through `onPaired`. It never decides what a paired phone does; that is
// `MainScreen`'s. Its one act beyond drawing is `pairDevice`, the pairing call itself, which
// is why it sits in this file rather than in a service the screen would have to be given.
//
// Onboarding is deliberately a single consent screen rather than a permission prompt per
// request (§19.6): the child sees the whole list once, agrees once, and can revisit it in
// Settings. Everything on it is visible to the child, and it says what is recorded rather
// than what is "protected".

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.CaptureBlocklist
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.PairLinkRequest
import com.jeffers.phonediary.data.PairingAttempt
import com.jeffers.phonediary.data.PairingCancelled
import com.jeffers.phonediary.data.PairingCode
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.RecoveryCode
import com.jeffers.phonediary.defaultDeviceName
import com.jeffers.phonediary.device.CapabilityReporter
import com.jeffers.phonediary.pairing.EnrollmentService
import com.jeffers.phonediary.sync.SyncScheduler
import com.jeffers.phonediary.ui.BulletLine
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.SectionHeading
import com.jeffers.phonediary.ui.TextAction
import com.jeffers.phonediary.ui.minimumTouchTarget

/**
 * The consent a child ticks before pairing. It states the agreement rather than asking
 * whether they understood — "I understand what this phone shares" asked for comprehension,
 * not permission, and the thing being agreed to was three paragraphs above it.
 */
private const val CONSENT_LABEL =
    "I agree that this phone records what is above and shares it with my family."

/**
 * How much text the code field will hold. Long enough for the whole invite link, which is
 * what lets `PairingCode.diagnose` say "you pasted the link" instead of the field quietly
 * keeping the first twelve characters of one.
 */
private const val MAX_TYPED_CHARS = 200

private fun onboardingCodeSupportingText(
    recoveryMode: Boolean,
    refusal: String,
    diagnosis: String,
    hint: String,
): String =
    when {
        // A square that was read and refused is the most recent thing the person did, so
        // it is said before anything about the field's leftovers -- otherwise a stale code
        // still sitting there reads as "Will pair with ..." and the square looks accepted.
        refusal.isNotEmpty() -> refusal
        recoveryMode -> "This is an existing-device recovery code. It keeps this phone's identity and local diary."
        diagnosis.isNotEmpty() -> diagnosis
        else -> hint
    }

private fun onboardingCodeIsError(
    recoveryMode: Boolean,
    code: String,
    recoveryCode: String?,
    diagnosisProblem: Boolean,
    refusal: String,
): Boolean =
    refusal.isNotEmpty() ||
        if (recoveryMode) code.isNotBlank() && recoveryCode == null else diagnosisProblem

private val DISCLOSURE =
    listOf(
        "App usage: which apps are in the foreground, and for how long.",
        "Screen on and off, and when the phone is unlocked.",
        "Which apps are installed, opened, added, and removed.",
        "Notification text, and approximate location — only when the parent's policy asks for it.",
        "Screen text and snapshots: the words visible on screen and low-resolution still " +
            "screenshots when the policy asks for it — recorded unredacted, including visible " +
            "password fields, never from an app your family has blocked, and never video.",
    )

/**
 * The one thing on the setup screen that is a promise rather than a disclosure.
 *
 * It used to be the last paragraph of "What is recorded", where a reader skimming a list of
 * bullets never reached it — and it is the sentence a parent is actually anxious about: not
 * what the app records, but what it cannot. Held here so the block that draws it and the
 * test that requires it cannot drift apart.
 */
private const val PRIVACY_GUARANTEE =
    "You can see everything that is recorded. The app cannot record audio or video, and " +
        "takes low-resolution still screenshots only when screen text is enabled by policy " +
        "and your consent."

internal sealed interface PairState {
    data object Idle : PairState

    data object Working : PairState

    /** The person pressed Cancel and the attempt stopped before the code was spent. */
    data object Cancelled : PairState

    data class Done(
        val enrollment: Enrollment,
    ) : PairState

    data class Failed(
        val message: String,
        /** True when the server said no such code exists, so recovery may still match. */
        val notFound: Boolean = false,
        /**
         * True when the same attempt can honestly be made again (see [isRetryable]).
         *
         * The dialog offers Retry only when it is, and the sentence already says which case
         * this is ("Wait a minute, then try again" versus "Pair it again with a new code"),
         * so the button and the words cannot disagree.
         */
        val retryable: Boolean = false,
    ) : PairState
}

/**
 * Enrollment: a fresh anonymous user for this device, a keypair generated on
 * this phone, and one call that binds both to the family whose code was typed.
 * Scheduling starts here rather than at first launch so an unpaired phone never
 * has a worker waking up to do nothing.
 */
@Composable
fun OnboardingScreen(
    /**
     * A link this app was given: a code to fill in, or the sentence explaining why the
     * link could not be used. It is only ever a prefill — the consent tick and the button
     * are still the only things that pair this phone — and a link that does not parse
     * shows its diagnosis rather than leaving the field empty with no explanation.
     */
    pairLink: PairLinkRequest? = null,
    /**
     * True when this phone holds setup records that cannot be read.
     *
     * The screen is shown either way -- there is nothing else to show -- but a phone in
     * this state is not a new one, and the difference is the whole reason the record is
     * kept: the diary is a separate store, pairing again adopts the same device row, and
     * nothing here deletes anything.
     */
    unreadableEnrollment: Boolean = false,
    onPaired: (Enrollment) -> Unit = {},
) {
    var consented by remember { mutableStateOf(false) }
    var showTransfer by remember { mutableStateOf(false) }
    // Saved rather than remembered: the phone this screen runs on is often being held in
    // one hand while the other reads a code off a laptop, and losing eight characters to a
    // rotation is losing the whole task.
    var code by rememberSaveable { mutableStateOf("") }
    // Which kind of code the person says they have. Not inferred from the characters:
    // a pairing code and a recovery code are both eight symbols from one alphabet, and
    // a screen that guessed would send a recovery code down the pairing path (or worse,
    // spend a recovery attempt on a typo). The tabs are for the legacy case too - a hex
    // token is recovery-only, and the tab says so before anything is submitted.
    var recoveryTab by rememberSaveable { mutableStateOf(false) }
    // The last square that was read and refused, in the words to show under the field.
    // Saved with the code: a rotation must not turn a refusal back into "Will pair with".
    var refusal by rememberSaveable { mutableStateOf("") }
    var state by remember { mutableStateOf<PairState>(PairState.Idle) }
    val scope = rememberCoroutineScope()
    // The attempt in flight, held so Cancel has something to stop. It is the screen's own
    // state rather than the coroutine scope's: a cancel has to be refused once the code is
    // spent, and that decision belongs to the run, not to whoever remembers the job.
    val run = remember { PairingRun.holder(scope) }

    val context = LocalContext.current
    // A link can arrive while this screen is already up, so the field follows the link it
    // carries rather than reading the intent once and forgetting it. The serial is what
    // makes each arrival a new request: the same code tapped twice still re-reads, and a
    // link that was refused shows its sentence instead of leaving the field empty with
    // nothing to explain. A link is always a pairing code, so it also puts the tabs back
    // on Pair: a link opened while Recover was selected would otherwise try to recover
    // with a pairing code.
    LaunchedEffect(pairLink?.serial) {
        // Applying the link is a pure step (PairLinkField.apply) so both the cold-start and
        // the warm-start path can be tested without the screen. The effect re-runs only
        // when a new link arrives, never while the person is typing.
        val field = applyPairLink(pairLink, PairLinkField(code, refusal, recoveryTab))
        code = field.code
        refusal = field.refusal
        recoveryTab = field.recoveryTab
    }
    val diagnosis = PairingCode.diagnose(code)
    val sendable = diagnosis.code
    val recoveryCode = RecoveryCode.toSendable(code)
    // The tab decides the path, with one exception: a legacy hex token cannot be a
    // pairing code (pairing codes never contain 0, 1, I or O), so it recovers wherever it
    // is pasted. Everything else follows what the person chose.
    val legacyOnly = recoveryCode != null && RecoveryCode.isLegacyOnly(recoveryCode)
    val recoveryMode = recoveryTab || legacyOnly
    var scanning by remember { mutableStateOf(false) }
    // What the scanner remembers between sheets: the codes already tried and the last
    // refusal. Held here because the sheet leaves composition between an attempt and its
    // result, and a square still in front of the camera must not be retried after a failure.
    val scanSession = remember { ScanSession() }
    val configured = BuildConfig.SUPABASE_ANON_KEY.isNotBlank()
    if (scanning) {
        // A scanned pairing or recovery square is consumed as if Continue had been pressed:
        // PairingScanner owns the decision (which tab it settles, whether it is spent at
        // all) and closes the sheet once the attempt has started. It reads a square with
        // the same rules the field does, so a zero-touch square yields its pairing code
        // and nothing else, and a refused one keeps the camera up with its sentence.
        PairingScanner(
            consented = consented,
            configured = configured,
            run = run,
            session = scanSession,
            onCode = { scanned -> code = scanned },
            onTab = { recoveryTab = it },
            onState = { state = it },
            onPaired = onPaired,
            onClose = { scanning = false },
        )
        return
    }
    val codeLabel =
        if (recoveryMode) "Recovery code from the parent" else "Pairing code from the parent"
    val codeSupportingText =
        onboardingCodeSupportingText(recoveryMode, refusal, diagnosis.sentence, PairingCode.hint)

    // The block list is shown here because it is a rule about this phone's
    // owner, not a secret held over them.
    // Read through CapturePolicy, which tolerates retention being stored as either
    // an Int (what the sync worker writes) or a String. Calling getString directly
    // crashed the app on launch with a ClassCastException on any phone that had
    // already synced a policy — the worst possible place for it, since this is the
    // screen a parent sees while setting the phone up.
    val capture = CaptureBlocklist(context)
    val blocked = capture.blocked().joinToString(", ")
    val retention = capture.retentionDays()

    // One card per question, in the order a parent asks it: what is recorded, what is
    // kept, what they are agreeing to, and the one action that starts it. The cards are
    // not decoration — each title is a heading a screen reader can jump between, so the
    // screen stops being one long run of sentences read from the top.
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SectionHeading(
            "Phone Diary",
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(
            "This phone keeps a diary of what happens on it, and shares it with a parent.",
            modifier =
                Modifier.clearAndSetSemantics {
                    contentDescription = "This phone keeps a diary of what happens on it, and shares it with a parent."
                },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Not a fresh phone: the setup record is there and cannot be read. Said before the
        // code field, because the first thing the person will wonder is whether they are
        // setting up a new phone or repairing one -- and because the honest answer is that
        // the diary is a separate store which this failure did not touch.
        if (unreadableEnrollment) {
            PdCalloutBox(
                sentence =
                    "This phone's own setup record could not be read, so it cannot tell whether " +
                        "it is still connected. Its diary is stored separately and has not been " +
                        "touched. Pairing it again reconnects it to the same phone entry, and " +
                        "nothing is deleted by trying.",
                tone = PdBadgeTone.Bad,
            )
        }

        PdCard(title = "What is recorded") {
            DISCLOSURE.forEach { line -> BulletLine(line) }
            // Lifted out of the paragraph this used to end, and drawn in the kit's calm
            // tone: a guarantee is a different kind of claim from a disclosure, and small
            // text under a list of bullets is where a guarantee goes to be skipped.
            PdCalloutBox(sentence = PRIVACY_GUARANTEE, tone = PdBadgeTone.Ok)
        }

        PdCard(title = "What is kept") {
            Text(
                "The diary keeps $retention days of activity.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (blocked.isBlank()) {
                    "No apps are blocked from recording."
                } else {
                    "Not recorded, at your family's request: " + blocked.split(',').joinToString(", ")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        PdCard(title = "Your agreement") {
            // The label is a sibling Text, so an unmerged row is announced as an unnamed
            // "unchecked" box: the one control that must be understood before anything is
            // recorded is the one a screen reader could not describe. Toggling the whole row
            // also makes the sentence itself tappable, which is the larger target.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .minimumTouchTarget()
                        .toggleable(
                            value = consented,
                            role = Role.Checkbox,
                            onValueChange = { consented = it },
                        ).semantics(mergeDescendants = true) {
                            // The field's own text semantics win over a modifier, so the name has
                            // to sit on a merged node.
                            contentDescription = CONSENT_LABEL
                        },
            ) {
                Checkbox(checked = consented, onCheckedChange = null)
                Text(CONSENT_LABEL, style = MaterialTheme.typography.bodyMedium)
            }

            // A disabled button with no explanation is a dead end: the parent taps, nothing
            // happens, and nothing says why. The consent tick is the usual reason, so the
            // sentence sits under the tick rather than under the button it disables.
            if (!consented) {
                Text(
                    "Tick the box above first. Pairing starts the diary, and nothing is " +
                        "recorded until you agree to what it records.",
                    modifier =
                        Modifier.clearAndSetSemantics {
                            contentDescription =
                                "Tick the box above first. Pairing starts the diary, and nothing is recorded until you agree to what it records."
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        PdCard(title = if (recoveryMode) "Recover this phone" else "Pair this phone") {
            // Two tabs rather than one field that guesses: the code itself cannot say which
            // flow it belongs to (both are eight symbols from one alphabet), and the person
            // holding the screen knows. Choosing "Recovery code" is what tells the phone to
            // reconnect this install instead of enrolling a new one.
            CodeKindTabs(recoveryMode = recoveryMode, onSelect = { recoveryTab = it })
            CodeKindNote(recoveryMode = recoveryMode)
            val codeIsError =
                onboardingCodeIsError(
                    recoveryMode = recoveryMode,
                    code = code,
                    recoveryCode = recoveryCode,
                    diagnosisProblem = diagnosis.isProblem,
                    refusal = refusal,
                )
            val codeToSend = sendable ?: recoveryCode
            val canSubmit =
                consented &&
                    configured &&
                    if (recoveryMode) recoveryCode != null else sendable != null
            Box(
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = code,
                    // Room for a whole invite link: truncating one to twelve characters would
                    // turn "you pasted the link" into a code that is silently wrong. A paste
                    // is read like a scan, so a pasted zero-touch square is refused with its
                    // sentence rather than left as a long line in the field.
                    onValueChange = { typed ->
                        val field = fieldAfterEdit(typed, code, recoveryTab, MAX_TYPED_CHARS)
                        refusal = field.refusal
                        recoveryTab = field.recoveryTab
                        code = field.code.orEmpty()
                    },
                    label = { Text(codeLabel) },
                    singleLine = true,
                    isError = codeIsError,
                    supportingText = {
                        // Once something is wrong the sentence says which character to look
                        // at; before anything is typed it says what a code looks like,
                        // because "pairing code" does not tell a parent that it is eight
                        // characters with no I, O, 0 or 1 in it.
                        Text(
                            codeSupportingText,
                            modifier =
                                Modifier.clearAndSetSemantics {
                                    contentDescription = codeSupportingText
                                },
                        )
                    },
                    keyboardOptions =
                        KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            imeAction = ImeAction.Done,
                        ),
                    keyboardActions =
                        KeyboardActions(
                            onDone = {
                                submitPairingIfReady(
                                    context = context,
                                    canSubmit = canSubmit,
                                    code = codeToSend,
                                    consented = consented,
                                    recoveryOnly = recoveryMode,
                                    state = state,
                                    run = run,
                                    onState = { state = it },
                                    onPaired = onPaired,
                                )
                            },
                        ),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .minimumTouchTarget()
                            .semantics {
                                if (codeIsError) error(codeSupportingText)
                            },
                )
            }

            // The same code, photographed instead of typed: a 20-character recovery code is
            // read in a hurry off a phone screen, and the camera is the one input this phone
            // has that does not mishear a letter. A good square is consumed at once -- the
            // same submission the button below makes -- so a single-use code is not left
            // waiting for a second tap.
            TextAction(label = "Scan the code instead", onClick = { scanning = true })

            // One control that says it is working: the kit's button owns its spinner, refuses
            // a second press while the first is in flight, and the cancel beside it is the
            // way out. Both live in their own composable, because the screen is already at
            // Detekt's complexity ceiling and this pair is where the cancel decision lives.
            PairingActions(
                recoveryMode = recoveryMode,
                enabled = canSubmit,
                code = codeToSend,
                consented = consented,
                state = state,
                run = run,
                onState = { state = it },
                onPaired = onPaired,
            )
            PairStateMessage(state)

            // A blocking failure is a dialog, not a line under the button (docs/18). It is
            // drawn from the same state the attempt wrote, so its sentence is ErrorText's
            // and never the server's own word. Dismissing puts the screen back where it was
            // before the attempt -- Idle, with the code still in the field to correct.
            val failure = pairFailure(state, sendable ?: recoveryCode)
            if (failure != null) {
                PdErrorDialog(
                    sentence = failure.sentence,
                    actionLabel = failure.actionLabel,
                    onAction =
                        if (failure.retries) {
                            {
                                state = PairState.Idle
                                // The same attempt, with the code still in the field: what
                                // the sentence advised when it said "try again".
                                startPairing(
                                    context = context,
                                    code = sendable ?: recoveryCode ?: return@PdErrorDialog,
                                    consented = consented,
                                    recoveryOnly = recoveryMode,
                                    run = run,
                                    onState = { state = it },
                                    onPaired = onPaired,
                                )
                            }
                        } else {
                            null
                        },
                    onDismiss = { state = PairState.Idle },
                )
            }

            if (!configured) {
                Text(
                    "This build has no backend configured, so pairing is disabled.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Text(
            "Nothing is uploaded until you pair, and nothing is recorded before you agree.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Restore, export and the debug/release note used to sit here, in the middle of
        // setting up a phone. A parent holding her daughter's handset has one job on this
        // screen; moving a diary between phones is a different job, and it was taking the
        // space and the attention of the first one.
        if (showTransfer) {
            TransferScreen(onBack = { showTransfer = false })
        } else {
            TextAction(label = "Moving to a new phone? Restore or export settings") {
                showTransfer = true
            }
        }
    }
}

/**
 * The one line under the button that says what just happened, if anything.
 */
@Composable
private fun PairStateMessage(state: PairState) {
    when (state) {
        is PairState.Done ->
            Text(
                "Paired. This phone is part of the family now, and the parent can see what it records. " +
                    "Recording starts on the next sync.",
                style = MaterialTheme.typography.bodyMedium,
            )
        is PairState.Cancelled ->
            Text(
                "Cancelled. Nothing on this phone changed, and the code was not used up unless " +
                    "this phone had already reached the server.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        is PairState.Working ->
            // The busy state is a live region so a screen reader hears both that something
            // is happening and that there is a way out of it -- the Cancel button beside
            // this line is the control, not the announcement.
            Text(
                "Working. This can be cancelled.",
                modifier =
                    Modifier.semantics(mergeDescendants = true) {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = "Working. This can be cancelled."
                    },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        else -> Unit
    }
}

/**
 * Chooses which kind of code is being entered: the two are the same shape, so the only
 * honest source of the answer is the person holding the phone.
 */
@Composable
private fun CodeKindTabs(
    recoveryMode: Boolean,
    onSelect: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
    ) {
        CodeKindChip(label = "Pair", selected = !recoveryMode, onClick = { onSelect(false) })
        CodeKindChip(label = "Recover", selected = recoveryMode, onClick = { onSelect(true) })
    }
}

/**
 * One of the two code-kind choices. Selected state is spoken, not only tinted, because a
 * fill alone is not a state every reader can see.
 */
@Composable
private fun CodeKindChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        modifier =
            Modifier
                .minimumTouchTarget()
                .semantics { stateDescription = if (selected) "Selected" else "Not selected" },
    )
}

/**
 * What each kind of code does, said before the button is pressed: with the two forms
 * identical, this is the only place the difference is visible.
 */
@Composable
private fun CodeKindNote(recoveryMode: Boolean) {
    Text(
        if (recoveryMode) {
            "A recovery code reconnects this phone to the family it already belongs to. " +
                "It keeps this phone's identity and its diary. The parent's portal shows it " +
                "beside the phone it belongs to."
        } else {
            "A pairing code adds this phone to the family as a new device. The parent's " +
                "portal shows it on the family page."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Spends [code] the one way the screen can: pairing first, recovery on NOT_FOUND.
 *
 * A pairing code and a recovery code are the same shape (eight symbols from one
 * alphabet), so the screen cannot tell them apart by looking. It tries ordinary pairing
 * first because recovery names an existing device row: a mistyped code must not spend a
 * recovery attempt against it. A legacy hex code is recovery-only and goes straight there.
 */
internal fun submitCode(
    context: Context,
    code: String,
    globalConsentAccepted: Boolean,
    recoveryOnly: Boolean,
    attempt: PairingAttempt = PairingAttempt(),
): PairState {
    if (recoveryOnly) {
        // Recovery re-binds the stored record too, so it is under the same latch: once
        // this returns true a cancel is refused and the attempt finishes.
        if (!attempt.beginCommit()) return PairState.Cancelled
        return recoverDevice(context, code, globalConsentAccepted)
    }
    // A phone that already holds an enrollment is re-pairing, not pairing: ask the
    // server whether the device it remembers still exists before this code is spent on
    // anything. The answer decides between reconnecting that same row and stopping with
    // a reason -- never between that row and a new one.
    if (DeviceStore(context).load() != null) {
        val rePaired = rePairDevice(context, code, globalConsentAccepted, attempt)
        if (rePaired is PairState.Cancelled) return rePaired
        // A recovery code and a pairing code have the same shape, and a recovery
        // authorization lives outside the device row, so re-pairing answers NOT_FOUND
        // for a perfectly good recovery code. Same fallback as the unpaired path --
        // but only for NOT_FOUND: an identity-verification refusal is terminal.
        return if (rePaired is PairState.Failed && rePaired.notFound) {
            if (!attempt.beginCommit()) PairState.Cancelled else recoverDevice(context, code, globalConsentAccepted)
        } else {
            rePaired
        }
    }
    if (!attempt.beginCommit()) return PairState.Cancelled
    val first = pairDevice(context, code, globalConsentAccepted)
    return if (first is PairState.Failed && first.notFound) {
        recoverDevice(context, code, globalConsentAccepted)
    } else {
        first
    }
}

/**
 * The verify-first path for a phone that still holds an enrollment.
 *
 * A refused re-pair keeps the old enrollment readable, so its failure is reported and
 * nothing is cleared. Success replaces the same device row's session/key binding.
 *
 * [attempt] is the cancel latch the screen holds. A cancel before the code is spent comes
 * back as [PairState.Cancelled] and nothing was written; a cancel after it is refused by
 * the save itself, so this returns the success and the screen keeps it.
 */
private fun rePairDevice(
    context: Context,
    code: String,
    globalConsentAccepted: Boolean,
    attempt: PairingAttempt = PairingAttempt(),
): PairState =
    EnrollmentService.rePair(context, code, defaultDeviceName(), attempt = attempt).fold(
        onSuccess = { enrollment ->
            ConsentPreferences(context).setGlobalConsentAccepted(globalConsentAccepted)
            // The row is the same one, so the inventory fingerprint stays valid: what the
            // server has for this device is what it had before.
            SyncScheduler.ensurePeriodic(context)
            SyncScheduler.syncNow(context)
            PairState.Done(enrollment)
        },
        onFailure = { error ->
            if (error is PairingCancelled) return@fold PairState.Cancelled
            android.util.Log.w("PD_PAIR", "re-pairing failed: ${error.message}", error)
            PairState.Failed(
                ErrorText.forRePair(error),
                notFound =
                    (error as? com.jeffers.phonediary.data.ApiException)?.error ==
                        com.jeffers.phonediary.data.ApiError.NOT_FOUND,
                retryable = isRetryable(error),
            )
        },
    )

private fun pairDevice(
    context: Context,
    code: String,
    globalConsentAccepted: Boolean,
): PairState =
    EnrollmentService.pair(context, code, defaultDeviceName()).fold(
        onSuccess = { enrollment ->
            // The app-level agreement is stored only after enrollment binds this phone to the
            // family. Native capabilities are reported immediately; category consent itself is
            // recorded later by ConsentCoordinator only after a policy and a real grant exist.
            ConsentPreferences(context).setGlobalConsentAccepted(globalConsentAccepted)
            runCatching {
                val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
                api.restoreSession(enrollment.toSession())
                api.persistSessionTo(DeviceStore(context))
                CapabilityReporter.report(api, context)
            }
            // A new pairing means a new device row on the server, which has none of the
            // app list the phone sent to the *old* one. The "already sent" fingerprint
            // lives in shared prefs and would otherwise survive re-pairing, so the
            // parent's app list stayed empty with no symptom on the phone.
            context
                .getSharedPreferences("inventory", 0)
                .edit()
                .clear()
                .apply()
            SyncScheduler.ensurePeriodic(context)
            SyncScheduler.syncNow(context)
            PairState.Done(enrollment)
        },
        // Not `error.message`: that is the server's word ("NOT_FOUND"), shown to a
        // parent holding a phone at the kitchen table.
        onFailure = { error ->
            val detail =
                if (error is com.jeffers.phonediary.data.ApiException) {
                    "${error.error} (raw=${error.rawCode}): ${error.message}"
                } else {
                    error.message ?: error.javaClass.simpleName
                }
            android.util.Log.w("PD_PAIR", "pairing failed: $detail", error)
            PairState.Failed(
                ErrorText.forPairing(error),
                notFound =
                    (error as? com.jeffers.phonediary.data.ApiException)?.error ==
                        com.jeffers.phonediary.data.ApiError.NOT_FOUND,
                retryable = isRetryable(error),
            )
        },
    )

private fun recoverDevice(
    context: Context,
    code: String,
    globalConsentAccepted: Boolean,
): PairState =
    EnrollmentService.recover(context, code, defaultDeviceName()).fold(
        onSuccess = { enrollment ->
            // Recovery keeps the local policy, diary, usage and receipt stores intact. Only
            // the server session/key binding changes, so do not run the pairing wipe or clear
            // the inventory fingerprint here.
            ConsentPreferences(context).setGlobalConsentAccepted(globalConsentAccepted)
            runCatching {
                val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
                api.restoreSession(enrollment.toSession())
                api.persistSessionTo(DeviceStore(context))
                CapabilityReporter.report(api, context)
            }
            SyncScheduler.ensurePeriodic(context)
            SyncScheduler.syncNow(context)
            PairState.Done(enrollment)
        },
        onFailure = { error ->
            PairState.Failed(ErrorText.forRecovery(error), retryable = isRetryable(error))
        },
    )
