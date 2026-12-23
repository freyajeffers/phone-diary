package com.jeffers.phonediary.screens

// The paired phone's home: the six cards a child sees, in the order a child asks.
//
// It was one composable in MainActivity.kt with three private cards inside it, and the
// activity could not keep it — eleven functions in a file, six of them screens. Moving it
// out is what lets the activity come back to being a lifecycle host.
//
// The order is the contract, not the layout: what state the phone is in, what is left today,
// whether a limit can stop anything yet, what has been recorded, what this phone is called,
// and the child's own copy of the diary. The three cards after `PairedScreen` are private
// because nothing but `PairedScreen` draws them, and `BackupAccessibilityTest`,
// `ComposeSemanticsContractTest` and `TransferBackupFlowTest` all read them by signature.

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.ConsentAccessSection
import com.jeffers.phonediary.GuardSection
import com.jeffers.phonediary.R
import com.jeffers.phonediary.admin.DeviceOwnerPairing
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceExport
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.DiaryExport
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.ScreenSnapshot
import com.jeffers.phonediary.data.SyncProblem
import com.jeffers.phonediary.data.myScreenSnapshot
import com.jeffers.phonediary.data.myScreenSnapshots
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.StorageState
import com.jeffers.phonediary.defaultDeviceName
import com.jeffers.phonediary.guard.LimitsSection
import com.jeffers.phonediary.ui.LocaleTime
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PdStatusBanner
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.TextAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The screen a paired phone returns to.
 *
 * It exists because the alternative was a lie: the app used to render onboarding forever, so
 * a phone that was reporting to a family looked exactly like one that had never been set up.
 *
 * The child home is six cards, in the order a child asks the questions:
 *
 * 1. **what state this phone is in** — the banner, with the check-in action under it, because
 *    the sentence the banner draws is the sentence that action changes;
 * 2. **what is left today** — `LimitsSection`: a sentence, a badge and a bar per app;
 * 3. **whether a limit can stop anything yet** — `GuardSection`, which draws nothing at all
 *    when the answer is "yes";
 * 4. **what has been recorded** — the receipt, collapsed until it is asked for;
 * 5. **what this phone is called**;
 * 6. **what is recorded, and the child's own copy of it**.
 *
 * The surfaces that are their own thing — collection consent, device management, the
 * backup/transfer flow — follow the six cards rather than interrupt them, and each is drawn by
 * the file that owns it. Folding a section of consent cards into one more card would nest
 * cards, and the transfer flow is a card of its own in `W02-26`.
 */
@Composable
fun PairedScreen(
    enrollment: Enrollment,
    /**
     * Null on a phone the family manages: Device Owner survives the wipe this action
     * performs, so re-pairing there leaves a handset governed by a policy it cannot fetch
     * (R9-AN-01). The caller decides, and a null callback draws no action at all rather
     * than a disabled one — a control that cannot work is worse than a sentence saying why.
     */
    onPairAgain: (() -> Unit)? = null,
    /** The pass wrote a new enrollment; the caller owns the state the header reads. */
    onCheckedIn: (Enrollment) -> Unit = {},
) {
    val storageState = DiaryDatabase.state()
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 1. What state this phone is in. What the phone says has to match what the server
        // does. It used to be a static promise made from a local file, so a phone whose family
        // was deleted went on claiming it was recording.
        val problem =
            SyncProblem.effective(
                enrollment.syncProblem,
                enrollment.lastSyncAtEpochMillis,
                enrollment.policyRevision,
            )
        val blocking = SyncProblem.isBlocking(problem)
        // One strip, three channels: the tone (sage when the phone is set up, brick when its
        // place in the family is in question), the silhouette and glyph that survive a reader
        // who cannot tell those two hues apart, and the sentence SyncProblem already
        // classifies. The title stays the screen's own heading size, because on this screen
        // the banner *is* the h1 a listener navigates by.
        PdStatusBanner(
            tone = if (blocking) PdBadgeTone.Bad else PdBadgeTone.Ok,
            title = if (blocking) "This phone needs setting up again" else "This phone is set up",
            sentence =
                SyncProblem.sentence(
                    problem,
                    enrollment.familyName,
                    enrollment.lastSyncAtEpochMillis,
                    System.currentTimeMillis(),
                ),
            titleStyle = MaterialTheme.typography.headlineSmall,
        )
        if (storageState == StorageState.CORRUPTED_OR_WIPED) {
            StorageHealthCard(state = storageState, onRepair = onPairAgain)
        }
        // The queue's own state, drawn only while it is holding something back: rows the
        // server refused are on the phone's dead-letter shelf and the family has a receipt.
        // A card rather than a line in the receipt list because it is a state, not an event.
        // Read once per composition of this screen: the shelf only changes during a sync,
        // and every sync that changes it ends by re-reading the enrollment this screen
        // already recomposes on.
        val quarantineContext = LocalContext.current
        val quarantineHealth =
            remember(quarantineContext) {
                runCatching { EventStore(quarantineContext).quarantineHealth() }.getOrNull()
            }
        if (quarantineHealth != null) QuarantineHealthCard(health = quarantineHealth)
        // The action sits under the sentence it changes. A phone that looks quiet may be
        // merely between windows, and this is the one way its owner can find out.
        SyncNowSection(onEnrollmentChanged = onCheckedIn)
        // How this phone is told, which is not the same question as what it is allowed: the
        // wake-up notices live in their own file, and the rest of this screen is a receipt of
        // the family's rules.
        PairedNoticeCards(canChooseDistributor = !blocking)

        // 2. What is left today, directly under the status sentence: "what am I allowed?" is
        // the first question this screen should answer, and a budget that only appears as a
        // wall is a trap. Shown even when sync is failing, because the guard keeps enforcing
        // the stored policy either way — hiding the rules exactly when the phone is detached
        // would hide what is still happening to the child. The section draws nothing at all if
        // no policy is stored.
        LimitsSection()

        // 3. Whether a limit can stop anything yet. Enforcement runs in the accessibility
        // service, so this is the one card that explains a budget which appears to do nothing;
        // it stops drawing itself the moment the service is on.
        GuardSection()

        // 4. What has been recorded: the README's promise, on the one screen a child can look
        // at rather than the parent's portal.
        ChildReceipt(active = !blocking)

        // 5. What this phone is called.
        DeviceNameCard(enrollment)

        // 6. What is recorded, and the child's own copy of it.
        DiaryCopyCard(enrollment)

        // 7. What this phone can prove about itself (W12-02G): its hardware key, the approved
        // build it is running, who has opened its records, and a one-tap proof export.
        ProofAndPrivacyCard(enrollment)

        // The surfaces below the six cards are their own thing and own their own drawing:
        // device management is a status list, consent is a section of consent cards, and the
        // backup/transfer flow arrives from `W02-26`.
        DeviceOwnerStatusScreen()
        // The deterrence question sits beside the management state because it answers the
        // same problem for the other tier: on an ordinary install Android can be made to ask
        // before this app is removed or switched off. It draws nothing on a managed phone,
        // nothing once accepted, and nothing before a family has published rules.
        UserSpaceAdminSection()
        ConsentAccessSection(enrollment)

        val rePair = onPairAgain
        val confirmingState = rememberDialogOpenState()
        val confirming = confirmingState.isOpen
        if (blocking && rePair != null) {
            PrimaryAction(label = "Pair this phone again", onClick = { confirmingState.show() })
        }

        // Without this, a phone whose family was removed or reset keeps a session that
        // fails every call, and the only way out the app offered was uninstalling it —
        // which erases a diary that may not have been exported.
        if (confirming && rePair != null) {
            AlertDialog(
                onDismissRequest = { confirmingState.dismiss() },
                properties = secureDialogProperties(),
                title = { Text("Pair this phone again?") },
                text = {
                    SecureDialogWindow()
                    Text(
                        "This forgets what is stored on this phone and takes you back to " +
                            "setup, where you enter a new code. Anything not exported is lost.",
                    )
                },
                confirmButton = {
                    TextAction(label = "Pair again") {
                        confirmingState.dismiss()
                        rePair()
                    }
                },
                dismissButton = {
                    TextAction(label = "Keep this phone") { confirmingState.dismiss() }
                },
            )
        }
        if (rePair == null) {
            Text(DeviceOwnerPairing.MANAGED_SENTENCE, style = MaterialTheme.typography.bodyMedium)
        } else if (!blocking) {
            TextAction(label = "Pair this phone again") { confirmingState.show() }
        }

        Spacer(Modifier.height(4.dp))
        BackupSection()

        // The days the phone has no signal at all: the queue leaves as a file, and the
        // family's rules come back as one. It sits after the backup card because it is the
        // narrower tool — a sync substitute, not a way to move to a new phone.
        SneakernetSection()

        // Last, and always present: the licences the app owes attribution for. Bottom of the
        // page because it is reference material, not something a child needs to act on — but
        // on the page, because SQLCipher's Community Edition licence asks for a location the
        // user can reach, and a file in a repository is not one.
        LicenceCard()
    }
}

/**
 * "What this phone has recorded" — the child's side of the transparency promise, and the
 * fourth of the child home's six cards.
 *
 * Deliberately a receipt, not a copy of the diary: the categories, the times, and the
 * app, never the words. A second copy of every notification body on the child's own
 * phone would be the opposite of a privacy feature.
 *
 * It is collapsible because the summary is the answer to the question a child actually
 * asks — "is it recording me right now?" — and thirty timestamped lines are the follow-up.
 * The disclosure is a real disclosure, not a toggle that lies about its state: the control
 * carries a `stateDescription`, and `expand`/`collapse` are attached to it, so TalkBack says
 * "collapsed" when it is, and a switch-access user can open the list from the actions menu
 * without hunting for the control that happens to be on screen.
 */
@Composable
private fun ChildReceipt(active: Boolean) {
    val context = LocalContext.current
    val log = remember { CaptureLog.forContext(context) }
    var expanded by remember { mutableStateOf(false) }
    // The list is a file that changes underneath us, and a receipt that only refreshes
    // when tapped shows the state from before the last thing was recorded — a quiet lie.
    // A slow tick costs one small file read every five seconds.
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            tick++
        }
    }
    val records = remember(tick, expanded) { log.all() }
    val today = remember(records) { log.today() }

    PdCard(title = "What this phone has recorded") {
        if (today.isEmpty()) {
            // "Recording starts when this phone next connects" used to sit here under a
            // header that had just said "Synced just now" — two true sentences that read
            // as a contradiction, and the empty list is the ordinary case, not an error.
            Text(
                if (active) {
                    "Nothing recorded today yet — this fills in as the phone is used."
                } else {
                    "Recording has not started yet."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            Text(
                today.entries.joinToString(" · ") { (word, count) ->
                    "$count ${CaptureLog.phrase(word, count)}"
                } + " today",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Your parent sees the same things. None of it is hidden from you.",
                modifier =
                    Modifier.clearAndSetSemantics {
                        contentDescription = "Your parent sees the same things. None of it is hidden from you."
                    },
                style = MaterialTheme.typography.bodySmall,
            )
            PdSecondaryButton(
                label = if (expanded) "Hide the list" else "See the list",
                modifier =
                    Modifier.semantics {
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                        // The actions menu is the difference between a list a switch-access
                        // user can open and one they can only stare at.
                        if (expanded) {
                            collapse {
                                expanded = false
                                true
                            }
                        } else {
                            expand {
                                expanded = true
                                true
                            }
                        }
                    },
                onClick = { expanded = !expanded },
            )
            if (expanded) {
                // The reader's own clock format, not "HH:mm": a 24-hour mask is a decision
                // about who reads this app, and the app now ships a language that writes
                // "3:15" where another writes "15:15".
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    records.take(30).forEachIndexed { index, record ->
                        // The label already says what happened ("Browser", "Approximate
                        // location"), so repeating the category on every row adds noise
                        // without information — the counts above are where categories live.
                        val what = record.label.ifBlank { CaptureLog.word(record.type) }
                        val verb = CaptureLog.verb(record.type)
                        val spoken =
                            "${LocaleTime.short(record.at)}  ${if (verb.isBlank()) what else "$verb $what"}"
                        Text(
                            spoken,
                            modifier =
                                Modifier.clearAndSetSemantics {
                                    // Identical events are valid, but duplicate speakable text
                                    // makes TalkBack's focus order ambiguous. Keep the visible
                                    // receipt unchanged and give each row its stable position.
                                    contentDescription = "$spoken, item ${index + 1} of ${records.take(30).size}"
                                },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Text(
                    "Words from notifications and screens are kept only if you agreed to them.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/**
 * 5. What this phone is called.
 *
 * The name the family's portal shows beside this phone, and the one place a child can change
 * it. A card of its own rather than a field at the bottom of another one, because the answer
 * is theirs: `Build.MODEL` is the name a parent already uses ("Pixel 7a"), and a family with
 * two phones of the same model needs the child to be able to say which is which.
 *
 * The answer to a save is a callout in its own tone and it is announced, because it arrives
 * while the eye is still on the button that produced it — a sentence in the quiet ink under a
 * control is a sentence nobody reads and a screen reader never mentions. Everything the press
 * touches (the session, the server, the stored name, and the inventory fingerprint that has to
 * be sent again) is one `runCatching`, so a failure leaves the card saying so instead of a
 * button that claims it is still saving.
 */
@Composable
private fun DeviceNameCard(enrollment: Enrollment) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(enrollment.deviceName.ifBlank { defaultDeviceName() }) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var saveState by remember { mutableStateOf("") }
    // The failure, as the dialog the rule asks for: a save that did not happen is a blocking
    // failure, while the field's own empty state is the inline case. Held separately from
    // [saveState] so the callout can keep saying what happened while the dialog is up, and
    // so dismissing the dialog leaves the card readable rather than blank.
    var saveFailed by remember { mutableStateOf<String?>(null) }

    PdCard(title = "What this phone is called") {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(60) },
            label = { Text("Name your family will see") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        PdPrimaryButton(
            label = if (saving) "Saving…" else "Save name",
            enabled = name.trim().isNotEmpty(),
            loading = saving,
            onClick = {
                saving = true
                saveState = ""
                scope.launch {
                    val outcome =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val api =
                                    PhoneDiaryApi(
                                        BuildConfig.SUPABASE_URL,
                                        BuildConfig.SUPABASE_ANON_KEY,
                                    )
                                api.restoreSession(enrollment.toSession())
                                api.persistSessionTo(DeviceStore(context))
                                api.renameDevice(enrollment.deviceId, name.trim())
                                DeviceStore(context).rename(name.trim())
                                // A freshly paired phone must introduce itself again: the
                                // server may be one this device has never spoken to.
                                context
                                    .getSharedPreferences("inventory", 0)
                                    .edit()
                                    .remove("fingerprint")
                                    .remove("sent_at")
                                    .apply()
                            }
                        }
                    saved = outcome.isSuccess
                    saveState =
                        outcome.fold(
                            onSuccess = { "Saved." },
                            onFailure = { ErrorText.forRename(it) },
                        )
                    saveFailed = outcome.exceptionOrNull()?.let { ErrorText.forRename(it) }
                    saving = false
                }
            },
        )
        if (saveState.isNotBlank() && saveFailed == null) {
            PdCalloutBox(
                sentence = saveState,
                tone = if (saved) PdBadgeTone.Ok else PdBadgeTone.Bad,
                announce = true,
            )
        }
        // A rename that failed stopped what the person was doing, so it is a dialog rather
        // than the quiet sentence above; the field keeps the typed name for the next try.
        val failure = saveFailed
        if (failure != null) {
            PdErrorDialog(sentence = failure, onDismiss = { saveFailed = null })
        }
    }
}

/** A file waiting on the document picker, and what to say once it is written. */
private data class PendingExport(
    val text: String,
    val entries: Int,
    val truncated: Boolean,
)

/**
 * 6. What is recorded, and the child's own copy of it.
 *
 * Two facts and one verb. The facts are the transparency paragraph — which categories, and
 * that the family sees the same thing — and the sentence about the file's first line, which is
 * written for the person holding the phone rather than the person who writes the format. The
 * verb saves the same file the portal can download, wherever the child chooses to keep it.
 *
 * The rows are fetched before the picker opens. Fetching after it meant a refusal — a stale
 * enrollment, say — left a 0-byte file that looked like a saved copy; that is exactly what the
 * test phone produced the first time this ran. The answer is a live region through
 * `BackupNoticeLine`: reading and writing a file takes long enough to need saying, and a
 * failure has to be heard rather than found.
 */
@Composable
private fun DiaryCopyCard(enrollment: Enrollment) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exportNotice by remember { mutableStateOf<BackupNotice?>(null) }
    var pendingExport by remember { mutableStateOf<PendingExport?>(null) }
    val previewsOpenState = rememberDialogOpenState()
    val previewsOpen = previewsOpenState.isOpen
    var previewsLoading by remember { mutableStateOf(false) }
    var previewsError by remember { mutableStateOf(false) }
    var previews by remember { mutableStateOf<List<ScreenSnapshot>>(emptyList()) }
    var previewsLoaded by remember { mutableStateOf(false) }
    // Loading is a property of the dialog being open, not of the tap that opened it: after a
    // rotation the flag is restored while this data is not, so the click alone would leave a
    // restored dialog showing "no previews" without ever asking. `previewsLoaded` keeps an
    // empty successful answer from re-fetching on every recomposition.
    LaunchedEffect(previewsOpen, previewsLoaded) {
        if (!previewsOpen || previewsLoaded) return@LaunchedEffect
        previewsLoading = true
        previewsError = false
        val result =
            withContext(Dispatchers.IO) {
                runCatching {
                    PhoneDiaryApi(
                        BuildConfig.SUPABASE_URL,
                        BuildConfig.SUPABASE_ANON_KEY,
                    ).also { it.restoreSession(enrollment.toSession()) }
                        .myScreenSnapshots(limit = 30)
                }
            }
        result.fold(
            onSuccess = { rows ->
                previews = rows.filterNot { it.isExpired() }
                previewsError = false
            },
            onFailure = {
                previews = emptyList()
                previewsError = true
            },
        )
        previewsLoaded = true
        previewsLoading = false
    }
    var selectedPreview by remember { mutableStateOf<ScreenSnapshot?>(null) }
    var selectedLoading by remember { mutableStateOf(false) }
    var selectedError by remember { mutableStateOf(false) }
    var selectedExpired by remember { mutableStateOf(false) }
    var rawPreview by remember { mutableStateOf(false) }
    val saveCopy =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/csv"),
        ) { uri ->
            val pending = pendingExport
            pendingExport = null
            if (uri == null || pending == null) return@rememberLauncherForActivityResult
            exportNotice = BackupNotice.working("Saving your copy…")
            scope.launch {
                exportNotice =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(pending.text.toByteArray(Charsets.UTF_8))
                            } ?: error("that file could not be opened")
                            val saved = "Saved ${pending.entries} entries to the file you chose."
                            BackupNotice.calm(
                                if (pending.truncated) {
                                    "$saved The file holds the first ${DiaryExport.MAX_LIMIT} entries; " +
                                        "later entries are not in it."
                                } else {
                                    saved
                                },
                            )
                        }.getOrElse {
                            BackupNotice.failed("Could not write the file: ${it.message ?: "unknown error"}")
                        }
                    }
            }
        }

    PdCard(title = "Your copy of this diary") {
        Text(
            "Which apps are open and for how long, screen on and off, unlocks, what is " +
                "installed, and notifications — and location or screen text only when your " +
                "family asks for it. Nothing is hidden from you: this phone can show " +
                "everything it has sent.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "Your family can see this too. Nothing here is recorded secretly.",
            style = MaterialTheme.typography.bodySmall,
        )
        PrimaryAction(
            label = "Save my copy of this diary",
            onClick = {
                exportNotice = BackupNotice.working("Reading your diary…")
                scope.launch {
                    val outcome =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val api =
                                    PhoneDiaryApi(
                                        BuildConfig.SUPABASE_URL,
                                        BuildConfig.SUPABASE_ANON_KEY,
                                    )
                                api.restoreSession(enrollment.toSession())
                                api.persistSessionTo(DeviceStore(context))
                                // An explicit window, not the RPC's 7-day default, and the
                                // server echoes back the window it used: the manifest is
                                // built from that echo, so the file never claims more than
                                // was exported.
                                val exported =
                                    api.exportDeviceEvents(
                                        from = DiaryExport.ALL_DIARY_START,
                                        to = java.time.Instant.now(),
                                        limit = DiaryExport.MAX_LIMIT,
                                    )
                                val text =
                                    DeviceExport.build(
                                        exported.rows,
                                        enrollment.deviceId,
                                        exported.from.toString(),
                                        exported.to.toString(),
                                    )
                                PendingExport(text, exported.rows.size, exported.truncated)
                            }
                        }
                    outcome.fold(
                        onSuccess = { pending ->
                            pendingExport = pending
                            // The picker is the next thing the person sees; a status line
                            // saying "Reading…" behind it would be a stale claim by then.
                            exportNotice = null
                            // The name the portal would give the same file, so a copy kept on
                            // the phone and one downloaded from the portal sort together;
                            // seconds rather than minutes keep two saves out of the same name.
                            saveCopy.launch(
                                DeviceExport.fileName(
                                    enrollment.deviceName,
                                    "csv",
                                    java.time.Instant.now(),
                                ),
                            )
                        },
                        onFailure = { exportNotice = BackupNotice.failed(ErrorText.forExport(it)) },
                    )
                }
            },
        )
        PrimaryAction(
            label = stringResource(R.string.screen_previews_action),
            onClick = {
                // Opening (or re-opening) always fetches again: the effect above does the
                // work, keyed on the dialog being open.
                previewsLoaded = false
                previewsOpenState.show()
                selectedPreview = null
            },
        )
        Text(
            // "checksum" is a word for the person who writes the file, not the one holding
            // the phone: say what it does instead of what it is called.
            "A file with this phone's diary — everything it has sent, or the first " +
                "${DiaryExport.MAX_LIMIT} entries if there are more — in the same shape " +
                "your family can download. The first line is a kind of fingerprint, so you can " +
                "tell whether anyone changed the file after you saved it.",
            style = MaterialTheme.typography.bodySmall,
        )
        // The child's copy is a transfer like any other: a failure has to be heard rather
        // than found.
        BackupNoticeLine(notice = exportNotice)
    }
    if (previewsOpen) {
        if (selectedPreview != null) {
            Dialog(
                onDismissRequest = {
                    selectedPreview = null
                    selectedError = false
                    selectedExpired = false
                },
                properties = secureDialogProperties(usePlatformDefaultWidth = false),
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    SecureDialogWindow()
                    ScreenPreviewFullScreenBody(
                        selected = selectedPreview,
                        raw = rawPreview,
                        onRawChange = { rawPreview = it },
                        onBack = {
                            selectedPreview = null
                            selectedError = false
                            selectedExpired = false
                            rawPreview = false
                        },
                    )
                }
            }
        } else {
            AlertDialog(
                onDismissRequest = { previewsOpenState.dismiss() },
                properties = secureDialogProperties(),
                title = { Text(stringResource(R.string.screen_previews_title)) },
                text = {
                    SecureDialogWindow()
                    ScreenPreviewDialogBody(
                        loading = previewsLoading || selectedLoading,
                        listError = previewsError,
                        detailError = selectedError,
                        detailExpired = selectedExpired,
                        previews = previews,
                        selected = null,
                        onSelect = { eventId ->
                            selectedLoading = true
                            selectedError = false
                            selectedExpired = false
                            scope.launch {
                                val result =
                                    withContext(Dispatchers.IO) {
                                        runCatching {
                                            PhoneDiaryApi(
                                                BuildConfig.SUPABASE_URL,
                                                BuildConfig.SUPABASE_ANON_KEY,
                                            ).also { it.restoreSession(enrollment.toSession()) }
                                                .myScreenSnapshot(eventId)
                                        }
                                    }
                                result.fold(
                                    onSuccess = { snapshot ->
                                        val expired = snapshot?.isExpired() == true
                                        selectedPreview = snapshot?.takeUnless { expired }
                                        selectedExpired = expired
                                        selectedError = snapshot == null
                                    },
                                    onFailure = { selectedError = true },
                                )
                                selectedLoading = false
                            }
                        },
                        onBack = {
                            selectedPreview = null
                            selectedError = false
                            selectedExpired = false
                            rawPreview = false
                        },
                    )
                },
                confirmButton = {
                    TextAction(label = stringResource(android.R.string.ok)) {
                        previewsOpenState.dismiss()
                        selectedPreview = null
                    }
                },
            )
        }
    }
}

@Composable
private fun ScreenPreviewFullScreenBody(
    selected: ScreenSnapshot?,
    raw: Boolean,
    onRawChange: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    if (selected == null) return
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextAction(label = stringResource(R.string.screen_previews_heading), onClick = onBack)
        // The same two views the parent's portal offers. The toggle only changes how the
        // already-fetched payload is drawn; neither branch writes it anywhere.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PdSecondaryButton(
                label = stringResource(R.string.screen_preview_schematic),
                onClick = { onRawChange(false) },
            )
            PdSecondaryButton(
                label = stringResource(R.string.screen_preview_raw_data),
                onClick = { onRawChange(true) },
            )
        }
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            if (raw) {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = selected.snapshot.verbatimJson(),
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(R.string.screen_preview_screen_text_label),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text =
                            selected.screenText.ifBlank {
                                stringResource(R.string.screen_preview_no_text)
                            },
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (selected.truncated) {
                        Text(stringResource(R.string.screen_preview_text_truncated))
                    }
                }
            } else {
                ScreenPreviewCanvas(
                    snapshot = selected.schematic,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        if (!raw) Text(stringResource(R.string.screen_preview_canvas_description))
        selected.expiresAtMillis?.let { expires ->
            Text(
                stringResource(
                    R.string.screen_preview_expires_label,
                    LocaleTime.short(expires),
                ),
            )
        }
    }
}

@Composable
private fun ScreenPreviewDialogBody(
    loading: Boolean,
    listError: Boolean,
    detailError: Boolean,
    detailExpired: Boolean,
    previews: List<ScreenSnapshot>,
    selected: ScreenSnapshot?,
    onSelect: (String) -> Unit,
    onBack: () -> Unit,
) {
    if (loading) {
        Text(stringResource(R.string.screen_preview_loading))
        return
    }
    if (selected == null) {
        when {
            detailExpired -> Text(stringResource(R.string.screen_preview_expired))
            detailError -> Text(stringResource(R.string.screen_preview_error))
            listError -> Text(stringResource(R.string.screen_previews_error))
            previews.isEmpty() -> Text(stringResource(R.string.screen_previews_empty))
            else ->
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.screen_previews_heading))
                    previews.forEach { preview ->
                        val app =
                            preview.appLabel?.takeIf { it.isNotBlank() }
                                ?: preview.appPackage?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.screen_preview_unknown_app)
                        val timestamp = preview.observedAtMillis?.let { LocaleTime.short(it) } ?: "—"
                        PdSecondaryButton(
                            label = "$app · $timestamp",
                            onClick = { onSelect(preview.eventId) },
                        )
                    }
                }
        }
        return
    }
    if (detailError || selected.isExpired()) {
        Text(
            stringResource(
                if (selected.isExpired()) {
                    R.string.screen_preview_expired
                } else {
                    R.string.screen_preview_unavailable
                },
            ),
        )
        return
    }
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextAction(label = stringResource(R.string.screen_previews_heading), onClick = onBack)
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 320.dp),
            contentAlignment = Alignment.Center,
        ) {
            ScreenPreviewCanvas(
                snapshot = selected.schematic,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(stringResource(R.string.screen_preview_canvas_description))
        selected.expiresAtMillis?.let { expires ->
            Text(
                stringResource(
                    R.string.screen_preview_expires_label,
                    LocaleTime.short(expires),
                ),
            )
        }
    }
}
