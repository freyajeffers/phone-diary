package com.jeffers.phonediary.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.backup.exportBackup
import com.jeffers.phonediary.backup.restoreBackup
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.media.QrScanSheet
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdDangerButton
import com.jeffers.phonediary.ui.PdOverlayScaffold
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.SectionHeading
import com.jeffers.phonediary.ui.TextAction
import kotlinx.coroutines.launch

// Everything that belongs to moving a diary between two phones, in one file.
//
// It was two composables in MainActivity.kt, and it could not stay there: the activity has a
// detekt budget of eleven functions and the transfer flow is the largest thing on it. Moving
// it out is not tidying — it is the invariant `W02-08` set and `W02-26` has to keep, because
// the next screen that needs to move a diary should be able to call one composable rather
// than grow the activity again.
//
// The three facts a person holding the phone is relying on:
//
// * **What a code costs.** A restore code is issued by a parent, read off the portal, and
//   spent on use. The field carries the shape and the reason it is wrong
//   (`RestoreCodeField`); the sentence under it says a code is not a PIN and nothing about it
//   is stored on this phone.
// * **What an import does to this phone.** The default keeps what is already here. Replacing
//   it is an explicit opt-out, and the choice is made *before* the button that spends the code
//   and says out loud what it will cost (`importNotice`).
// * **What an export does to this phone.** The backup is written, registered with the server,
//   and only then is the diary erased and the pairing removed; if the export fails, nothing is
//   cleared. That is what makes exporting the thing to do before an uninstall, and it is why
//   the action is behind a confirmation and drawn as the destructive control it is.
//
// Nothing here decides a colour: every surface, ink and control is a kit component or a
// Material role, so the five themes arrive without touching this file.

/**
 * Everything that belongs to moving a diary between phones, kept off the setup screen.
 *
 * The rule this encodes: a screen a worried parent reaches while holding someone else's
 * phone should ask for one thing. Restore codes, exports and build-signing explanations
 * are real and necessary — they are simply not that thing.
 */
@Composable
fun TransferScreen(onBack: () -> Unit) {
    PdOverlayScaffold(onBack = onBack) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionHeading(text = "Moving to a new phone")
            Text(
                "Restore this phone's settings from another phone, or export this one before you uninstall.",
                style = MaterialTheme.typography.bodySmall,
            )
            BackupSection()
            TextAction(label = "Back to setup", onClick = onBack)
        }
    }
}

/**
 * Whether the import action can be pressed: a code that is worth sending, a screen that is
 * not already moving a diary, and a phone that is not already reporting.
 *
 * A paired phone has live state to protect, so restore is an onboarding step and not an
 * option here — overwriting a live device is how it ends up half one thing and half another.
 * Pure, so the button's own enablement is measured rather than read out of a composition.
 */
internal fun importEnabled(
    paired: Boolean,
    code: String,
    busy: Boolean,
): Boolean = !paired && !busy && code.isNotBlank()

/**
 * What the merge choice does, in the words the screen says and the tone it says them in.
 *
 * Merging is a consequence of the person's own choice and can leave a phone holding two
 * devices' state, so it is a warning that interrupts rather than a sentence that waits.
 * Replacing is an explicit opt-out from the safe default, and it says so calmly. One function so the
 * warning and its tone cannot disagree — the same reason `BackupNotice` carries its tone.
 */
internal fun importNotice(keepExisting: Boolean): BackupNotice =
    if (keepExisting) {
        BackupNotice.warning(MERGE_WARNING)
    } else {
        BackupNotice.calm(REPLACE_SENTENCE)
    }

/**
 * The restore gate: the one credential a transfer asks for, and the one choice about what it
 * does to what is already on this phone.
 *
 * Both controls sit on the 48dp floor — the field carries it, and `BackupChoiceRow` puts the
 * whole row on it rather than only its tick — because this is the block a person uses with a
 * code in one hand and a phone in the other. The action it enables is the *Import backup*
 * button in the section's action row below, so export and import stay the pair that wraps at
 * 200% font scale.
 */
@Composable
internal fun RestoreGateSection(
    code: String,
    onCodeChange: (String) -> Unit,
    keepExisting: Boolean,
    onKeepExistingChange: (Boolean) -> Unit,
    busy: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
    ) {
        var scanning by remember { mutableStateOf(false) }
        if (scanning) {
            // The portal shows the restore code as a square too; scanning it fills the field
            // the same way typing does. Nothing is imported until Import backup is pressed.
            QrScanSheet(
                onText = { scanned ->
                    onCodeChange(scanned.trim().take(64))
                    scanning = false
                },
                onDismiss = { scanning = false },
            )
            return
        }
        // The field carries the masking, the keyboard and the hint about what a code looks
        // like; the words about what a code *means* stay here, on the screen.
        RestoreCodeField(
            value = code,
            onValueChange = onCodeChange,
            enabled = !busy,
        )
        TextAction(
            label = "Scan the code instead",
            enabled = !busy,
            onClick = { scanning = true },
        )
        Text(
            "Restoring needs a one-time code from the parent portal. It is spent on use, " +
                "and nothing about it is stored on this phone — there is no PIN to reuse.",
            style = MaterialTheme.typography.bodySmall,
        )
        // One control rather than a tick beside a sentence: the sentence is what the
        // choice means, so it is part of the target, and the row carries the 48dp floor.
        // It sits above the buttons on purpose — the choice is made before the action that
        // acts on it, not after.
        BackupChoiceRow(
            label = "Keep existing data on this phone (recommended)",
            checked = keepExisting,
            enabled = !busy,
            onCheckedChange = onKeepExistingChange,
        )
        val note = importNotice(keepExisting)
        if (keepExisting) {
            // The consequence of a choice the person just made, so it interrupts rather
            // than waiting to be swiped to.
            BackupNoticeLine(notice = note)
        } else {
            Text(note.sentence, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * Moving between builds.
 *
 * A debug build and a release build share the package name but not a signing key, so
 * Android will not install one over the other: the only way across is uninstall,
 * which erases the diary *and* the Keystore entry that unlocks the device's private
 * key. Exporting first is what keeps the phone the same device afterwards, so it is
 * on the first screen rather than buried in settings — the moment someone needs it is
 * the moment they are about to uninstall.
 */
@Composable
fun BackupSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Restore belongs to onboarding: a paired phone has live state to protect.
    val paired = remember { DeviceStore(context).load() != null }
    var restoreCode by remember { mutableStateOf("") }
    val exportGate = remember { ExportClearGate() }
    var confirmClear by remember { mutableStateOf(false) }
    var keepExisting by remember { mutableStateOf(DEFAULT_KEEP_EXISTING) }
    // What this screen is saying, and how loudly. One piece of state rather than a message
    // plus a separate busy flag: the controls are busy exactly while the line says a job is
    // running, so a spinner and an enabled button cannot disagree about it, and every
    // sentence the screen produces — progress, result, refusal — is announced once.
    var notice by remember { mutableStateOf<BackupNotice?>(null) }
    val busy = notice?.tone == BackupNotice.Tone.Working

    val createDocument =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream"),
        ) { uri ->
            if (uri == null) {
                exportGate.reset()
                notice = BackupNotice.calm("Export canceled. Nothing was cleared.")
                return@rememberLauncherForActivityResult
            }
            notice = BackupNotice.working("Writing the backup…")
            scope.launch {
                // Dispatched inside exportBackup: the write, the registration and the
                // teardown that erases this phone are all blocking work and none of
                // them belongs on the thread drawing the screen.
                val outcome =
                    runCatching {
                        exportBackup(
                            context = context,
                            uri = uri,
                            api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY),
                        )
                    }
                notice =
                    outcome.fold(
                        onSuccess = { result ->
                            BackupNotice.calm(
                                buildString {
                                    append("Backup written: ")
                                    append("${result.prefFiles} settings files, ${result.prefEntries} values")
                                    // Not "identity included": the key never leaves the
                                    // phone (R3-01), so the sentence must not promise a
                                    // move this build deliberately does not perform.
                                    append(". This phone pairs again to use it.")
                                },
                            )
                        },
                        // A platform message read aloud is "open failed: EACCES", so the
                        // export table phrases it before the live region speaks it.
                        onFailure = {
                            exportGate.reset()
                            BackupNotice.failed(ErrorText.forExport(it))
                        },
                    )
            }
        }

    val openDocument =
        rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri != null) {
                val code = restoreCode
                notice = BackupNotice.working("Reading the backup…")
                scope.launch {
                    // The order lives in restoreBackup: the file's own header is checked
                    // before the code is named to the server, and nothing local is
                    // cleared until the payload has been opened and verified. It also
                    // reads the file once, so the bytes the server hashed are the bytes
                    // that get restored rather than a second read of the same document.
                    val outcome =
                        runCatching {
                            restoreBackup(
                                context = context,
                                uri = uri,
                                code = code,
                                api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY),
                                clearExisting = !keepExisting,
                            )
                        }
                    notice =
                        outcome.fold(
                            onSuccess = { result ->
                                // A spent code left in the field invites a second tap
                                // that fails as "not valid", which reads like a bug.
                                restoreCode = ""
                                BackupNotice.calm(
                                    buildString {
                                        if (result.deviceRestored) {
                                            append("Restored. This phone keeps its identity — sync will resume.")
                                        } else {
                                            append("Settings restored, but no device identity was in that ")
                                            append("backup. Pair again.")
                                        }
                                        // Refused entries are named as a count: a restore that
                                        // quietly dropped half a payload is the failure this
                                        // count exists to make visible.
                                        if (result.refused > 0) {
                                            append(" ${result.refused} entries were refused.")
                                        }
                                    },
                                )
                            },
                            // A refusal, not a status: a spent code, a refused payload or a
                            // file that is not a backup interrupts whatever is being read
                            // instead of waiting behind it.
                            onFailure = { BackupNotice.failed(ErrorText.forRestore(it)) },
                        )
                }
            }
        }

    // On a phone that is already reporting, this block is not a task — it is an
    // engineer's note, and it was the bulk of the screen. A parent holding their
    // child's phone read "debug and release build" and "divergent device" and had to
    // decide whether they were meant to do something about it. Collapsed by default
    // here; open during onboarding, where restoring is how a phone moves.
    var showBuildTools by remember { mutableStateOf(!paired) }
    if (!showBuildTools) {
        TextAction(label = "Open transfer and restore tools") { showBuildTools = true }
        return
    }

    Spacer(Modifier.height(8.dp))
    SectionHeading(text = "Moving to another build")
    Text(
        "A debug and a release build cannot install over each other, and uninstalling " +
            "erases everything. Export here first, install the other build, then import " +
            "with a code a parent issues from the portal. The file is encrypted with a key " +
            "this family's server holds, and the server refuses any file it did not see " +
            "this phone write.",
        style = MaterialTheme.typography.bodySmall,
    )

    if (paired) {
        Text(
            "This phone is already set up, so restore is not offered here. To move settings " +
                "onto this phone, uninstall and reinstall it first: restore is an " +
                "onboarding step, and overwriting a live device is how it ends up half " +
                "one thing and half another.",
            style = MaterialTheme.typography.bodySmall,
        )
    } else {
        RestoreGateSection(
            code = restoreCode,
            onCodeChange = { restoreCode = it },
            keepExisting = keepExisting,
            onKeepExistingChange = { keepExisting = it },
            busy = busy,
        )
    }

    Text(
        "Exporting clears this phone: the diary is erased and the phone is unpaired as " +
            "soon as the file is written. That is deliberate — a phone that keeps " +
            "recording after its diary was copied becomes a second, divergent device.",
        style = MaterialTheme.typography.bodySmall,
    )

    // Export and import are a pair of full-width actions, and a pair is what stops fitting
    // first: at 200% font scale the second label would be cut off rather than wrapped.
    PdActionFlow {
        PrimaryAction(
            label = "Export backup",
            enabled = !busy && !exportGate.isStarted,
            onClick = {
                if (exportGate.open()) confirmClear = true
            },
        )
        if (!paired) {
            PrimaryAction(
                label = "Import backup",
                enabled = importEnabled(paired, restoreCode, busy),
                onClick = {
                    runCatching { openDocument.launch(arrayOf("*/*")) }
                        .onFailure { notice = BackupNotice.failed("No file picker is available on this phone.") }
                },
            )
        }
    }

    if (confirmClear) {
        ExportClearDialog(
            onConfirm = {
                if (exportGate.confirm()) {
                    confirmClear = false
                    runCatching { createDocument.launch("phone-diary-backup.pdb") }
                        .onFailure {
                            exportGate.reset()
                            notice = BackupNotice.failed("No file picker is available on this phone.")
                        }
                }
            },
            onCancel = {
                if (exportGate.cancel()) confirmClear = false
            },
        )
    }

    // Progress, the result and the refusal in one line, as a live region: a person who
    // cannot see the spinner is not left in silence while a whole diary moves.
    BackupNoticeLine(notice = notice)
}

/**
 * The one question a destructive export asks before it erases anything.
 *
 * The destructive confirm is a `PdDangerButton`, not the quiet link that opens a settings
 * page: it is the one control on this screen that deletes a diary. Cancel is declared before the
 * danger action and receives focus when the modal opens; Material's button row keeps the danger
 * action second in the visual order. The gate in [BackupSection] makes a rapid second tap a
 * no-op.
 */
@Composable
private fun ExportClearDialog(
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val cancelFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        cancelFocusRequester.requestFocus()
    }
    val cancelButton: @Composable () -> Unit = {
        TextAction(label = "Cancel", modifier = Modifier.focusRequester(cancelFocusRequester), onClick = onCancel)
    }
    val dangerButton: @Composable () -> Unit = {
        PdDangerButton(label = "Export and clear") { onConfirm() }
    }

    AlertDialog(
        onDismissRequest = onCancel,
        properties = secureDialogProperties(),
        title = { Text("Export and clear this phone?") },
        text = {
            // Inside this slot, not beside `AlertDialog`: LocalView here is the dialog's own
            // decor view, which is what `DialogWindowProvider` needs to reach.
            SecureDialogWindow(onSecurityFailure = onCancel)
            // The list names every local state category [BackupService] clears, so the person
            // can decide with the same information the operation will use.
            Text(
                "The backup will be written and registered first. Then this phone will delete " +
                    "its diary database, settings and preferences, app files and caches, pairing " +
                    "record, and device wrapping key. If the export fails, nothing is deleted.",
            )
        },
        confirmButton = dangerButton,
        dismissButton = cancelButton,
    )
}

/** The restore choice that protects data unless the person explicitly opts into replacement. */
internal const val DEFAULT_KEEP_EXISTING = true

/** What a merge would cost, in the words the screen uses. */
internal const val MERGE_WARNING =
    "Import will merge the backup into this phone's current data. Two devices' state merged " +
        "is a device that is neither."

/** The sentence read when the person opts out of preserving existing data. */
private const val REPLACE_SENTENCE = "Import clears this phone first, then writes the backup, replacing existing data."
