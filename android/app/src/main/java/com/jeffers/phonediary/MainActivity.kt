package com.jeffers.phonediary

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.jeffers.phonediary.admin.DeviceOwnerScheduleCoordinator
import com.jeffers.phonediary.backup.exportBackup
import com.jeffers.phonediary.backup.restoreBackup
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceExport
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.EnrollmentService
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.ExportRow
import com.jeffers.phonediary.data.PairingCode
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.SyncProblem
import com.jeffers.phonediary.device.CapabilityReporter
import com.jeffers.phonediary.push.PushEndpointCleanup
import com.jeffers.phonediary.push.UnifiedPushRegistrar
import com.jeffers.phonediary.sync.SyncScheduler
import com.jeffers.phonediary.ui.AppSurface
import com.jeffers.phonediary.ui.BackupChoiceRow
import com.jeffers.phonediary.ui.BackupNotice
import com.jeffers.phonediary.ui.BackupNoticeLine
import com.jeffers.phonediary.ui.BulletLine
import com.jeffers.phonediary.ui.DeviceOwnerStatusScreen
import com.jeffers.phonediary.ui.LimitsSection
import com.jeffers.phonediary.ui.PairedNoticeCards
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdDangerButton
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PdStatusBanner
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.RestoreCodeField
import com.jeffers.phonediary.ui.SectionHeading
import com.jeffers.phonediary.ui.SyncNowSection
import com.jeffers.phonediary.ui.TextAction
import com.jeffers.phonediary.ui.minimumTouchTarget
import com.jeffers.phonediary.update.SelfUpdatePrompt
import com.jeffers.phonediary.update.SelfUpdateScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The consent a child ticks before pairing. It states the agreement rather than asking
 * whether they understood — "I understand what this phone shares" asked for comprehension,
 * not permission, and the thing being agreed to was three paragraphs above it.
 */
private const val CONSENT_LABEL =
    "I agree that this phone records what is above and shares it with my family."

/** Long enough to swallow an app switch, short enough to feel immediate. */
private const val FOREGROUND_SYNC_INTERVAL_MS = 20_000L

/**
 * How much text the code field will hold. Long enough for the whole invite link, which is
 * what lets `PairingCode.diagnose` say "you pasted the link" instead of the field quietly
 * keeping the first twelve characters of one.
 */
private const val MAX_TYPED_CHARS = 200

/**
 * Onboarding. Deliberately a single consent screen rather than a permission
 * prompt per request (§19.6): the child sees the whole list once, agrees once,
 * and can revisit it in Settings.
 *
 * Everything on this screen is visible to the child, and it says what is
 * recorded rather than what is "protected".
 */
class MainActivity : ComponentActivity() {
    /** Wall clock of the last foreground sync, so resuming twice does not sync twice. */
    private var lastForegroundSyncAt = 0L

    /**
     * A code a `phonediary://pair?code=…` link carried, waiting for the setup screen.
     *
     * Held by the activity rather than by the screen because the same link arrives twice
     * in the two ways a link can: as the intent that started the app, and later through
     * [onNewIntent] while it is already running. It only ever fills the field — pairing
     * still needs the consent tick and the button — so a link can point at the right
     * screen but can never enrol a phone by itself.
     */
    private var incomingCode by mutableStateOf<String?>(null)

    override fun onResume() {
        super.onResume()
        runCatching { DeviceOwnerScheduleCoordinator.applyToActivity(this) }
            .onFailure { error -> Log.w("PD_DEVICE_OWNER", "focus lifecycle reconciliation failed", error) }
        // Cheap, and it must not be behind the sync throttle: the child opening the app is
        // exactly when the notice should be right.
        val watchdogRefresh =
            runCatching {
                com.jeffers.phonediary.limits.LimitsWatchdog
                    .refresh(this)
            }
        val watchdogError = watchdogRefresh.exceptionOrNull()
        watchdogError?.let { error ->
            Log.e("PD_LIMITS", "watchdog refresh failed; continuing to UI", error)
        }
        val now = System.currentTimeMillis()
        val enrollment = DeviceStore(applicationContext).load()
        if (enrollment == null) return
        // Re-registration is a cheap accelerator check and never replaces the
        // periodic or foreground sync paths.
        UnifiedPushRegistrar.registerIfAvailable(applicationContext)
        if (now - lastForegroundSyncAt < FOREGROUND_SYNC_INTERVAL_MS) return
        lastForegroundSyncAt = now
        android.util.Log.i("PD_SYNC", "foreground sync on resume")
        lifecycleScope.launch {
            runCatching {
                com.jeffers.phonediary.sync.SyncWorker
                    .runNow(applicationContext)
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // The second half of the deep link: the app was already running when the parent
        // tapped it. Filling the field is the whole of it — the consent tick and the
        // button are still the only things that can pair this phone.
        PairingCode.fromUri(intent.data?.toString().orEmpty())?.let { incomingCode = it }
        runCatching { DeviceOwnerScheduleCoordinator.applyToActivity(this) }
            .onFailure { error -> Log.w("PD_DEVICE_OWNER", "focus command reconciliation failed", error) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before super.onCreate, because the window has to be told it is edge-to-edge
        // before the decor is laid out; done after, the first frame is still drawn inside
        // the old bars and the app appears to jump once the screen settles.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // The intent that started the app may be a pairing link. Read once, on a fresh
        // start: after a rotation the field restores its own text, and re-reading the same
        // intent would overwrite whatever had been typed over the prefilled code.
        if (savedInstanceState == null) {
            incomingCode = PairingCode.fromUri(intent?.data?.toString().orEmpty())
        }

        // Android 13+ will not post the watchdog notice without this. Asked once, and only
        // on a paired phone — a phone in setup has nothing to say yet.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            com.jeffers.phonediary.data
                .DeviceStore(this)
                .load() != null &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4101)
        }

        // Sync on resume rather than only on create: coming back to the app is exactly
        // when a parent expects the diary to be current, and on an image whose job
        // scheduler accepts work and never dispatches it, this is the only path that
        // runs at all. Throttled, so flipping between apps does not hammer the server.
        setContent {
            PhoneDiaryTheme {
                AppSurface {
                    val context = applicationContext
                    LaunchedEffect(Unit) {
                        val updaterScheduling =
                            runCatching {
                                SelfUpdateScheduler.ensurePeriodic(context)
                            }
                        val updaterError = updaterScheduling.exceptionOrNull()
                        updaterError?.let { error ->
                            Log.e("PD_UPDATE", "periodic updater scheduling failed; continuing to UI", error)
                        }
                    }
                    SelfUpdatePrompt(context)
                    // The screen follows what is stored, not what this launch happened to
                    // show. Before this, a paired phone rendered onboarding forever: the
                    // parent entered a code, the server created the device, and the app
                    // looked unchanged — so she did it again and made a second phone.
                    var enrollment by remember { mutableStateOf(DeviceStore(context).load()) }
                    // A sync runs in the background, so the screen has to notice when it
                    // fails: otherwise a phone the server no longer knows keeps showing
                    // "This phone is set up" until the parent happens to reopen it.
                    LaunchedEffect(enrollment?.deviceId) {
                        while (true) {
                            delay(5_000)
                            val fresh = DeviceStore(context).load() ?: break
                            if (fresh != enrollment) enrollment = fresh
                        }
                    }
                    val paired = enrollment
                    if (paired == null) {
                        OnboardingScreen(prefillCode = incomingCode, onPaired = { enrollment = it })
                    } else {
                        // Opening the app is the one moment a parent is watching the
                        // portal, so it is the one moment a pending policy should land.
                        // Without this, "publish then check the phone" waits for the
                        // background window (up to 15 minutes), and a limit that takes
                        // that long reads as a limit that did not work — a test harness
                        // timed out at seven minutes while the phone sat on the previous
                        // revision. Unique work with REPLACE, so repeated opens coalesce.
                        LaunchedEffect(paired.deviceId) { SyncScheduler.syncNow(context) }
                        PairedScreen(
                            enrollment = paired,
                            onPairAgain = {
                                val previousEnrollment = paired
                                lifecycleScope.launch(Dispatchers.IO) {
                                    // Bind cleanup to the old enrollment before clearing it.
                                    // A delayed worker must never read a future pairing.
                                    if (!PushEndpointCleanup.prepareForIdentityClear(
                                            applicationContext,
                                            previousEnrollment,
                                        )
                                    ) {
                                        return@launch
                                    }
                                    // Everything keyed to this device belongs to a family
                                    // that may no longer exist; pairing already clears the
                                    // same state, and leaving it would make a new family
                                    // inherit a stranger's policy and ledger.
                                    DeviceStore(context).clear()
                                    com.jeffers.phonediary.data
                                        .PolicyStore(context)
                                        .clear()
                                    com.jeffers.phonediary.guard
                                        .BonusStore(context)
                                        .clear()
                                    com.jeffers.phonediary.guard
                                        .UsageLedger(context)
                                        .clear()
                                    withContext(Dispatchers.Main) { enrollment = null }
                                }
                            },
                            // The header, the limits section and the receipt all read this
                            // same state, so a check-in has to land here to be visible at once.
                            onCheckedIn = { enrollment = it },
                        )
                    }
                }
            }
        }
    }
}

private val DISCLOSURE =
    listOf(
        "App usage: which apps are in the foreground, and for how long.",
        "Screen on and off, and when the phone is unlocked.",
        "Which apps are installed, opened, added, and removed.",
        "Notification text, and approximate location — only when the parent's policy asks for it.",
        "Screen text: the words visible on screen when the policy asks for it. Never in a " +
            "password field, never from an app your family has blocked, and only a short " +
            "excerpt each time rather than a recording.",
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
    "You can see everything that is recorded. The app cannot record audio or video, cannot " +
        "read passwords, and cannot take screenshots."

private sealed interface PairState {
    data object Idle : PairState

    data object Working : PairState

    data class Done(
        val enrollment: Enrollment,
    ) : PairState

    data class Failed(
        val message: String,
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
    /** A code a `phonediary://pair?code=…` link carried; filled in, never acted on. */
    prefillCode: String? = null,
    onPaired: (Enrollment) -> Unit = {},
) {
    var consented by remember { mutableStateOf(false) }
    var showTransfer by remember { mutableStateOf(false) }
    // Saved rather than remembered: the phone this screen runs on is often being held in
    // one hand while the other reads a code off a laptop, and losing eight characters to a
    // rotation is losing the whole task.
    var code by rememberSaveable { mutableStateOf("") }
    var state by remember { mutableStateOf<PairState>(PairState.Idle) }
    val scope = rememberCoroutineScope()

    val context = LocalContext.current
    // A link can arrive while this screen is already up, so the field follows the code it
    // carries rather than reading the intent once and forgetting it.
    LaunchedEffect(prefillCode) {
        if (!prefillCode.isNullOrBlank()) code = prefillCode
    }
    val diagnosis = PairingCode.diagnose(code)
    val sendable = diagnosis.code
    val configured = BuildConfig.SUPABASE_ANON_KEY.isNotBlank()

    // The block list is shown here because it is a rule about this phone's
    // owner, not a secret held over them.
    // Read through CapturePolicy, which tolerates retention being stored as either
    // an Int (what the sync worker writes) or a String. Calling getString directly
    // crashed the app on launch with a ClassCastException on any phone that had
    // already synced a policy — the worst possible place for it, since this is the
    // screen a parent sees while setting the phone up.
    val capture =
        com.jeffers.phonediary.apps
            .CapturePolicy(context)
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
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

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
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        PdCard(title = "Pair this phone") {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) {
                            contentDescription = "Pairing code from the parent"
                        },
            ) {
                OutlinedTextField(
                    value = code,
                    // Room for a whole invite link: truncating one to twelve characters would
                    // turn "you pasted the link" into a code that is silently wrong.
                    onValueChange = { code = it.take(MAX_TYPED_CHARS) },
                    label = { Text("Pairing code from the parent") },
                    singleLine = true,
                    isError = diagnosis.isProblem,
                    supportingText = {
                        // Once something is wrong the sentence says which character to look
                        // at; before anything is typed it says what a code looks like,
                        // because "pairing code" does not tell a parent that it is eight
                        // characters with no I, O, 0 or 1 in it.
                        Text(if (diagnosis.sentence.isNotEmpty()) diagnosis.sentence else PairingCode.hint)
                    },
                    keyboardOptions =
                        KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            imeAction = ImeAction.Done,
                        ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // One control that says it is working: the kit's button owns its spinner, refuses
            // a second press while the first is in flight, and is the only thing in the row,
            // so at 200% font scale the spinner cannot wrap away from the label it belongs to.
            PdActionFlow {
                PdPrimaryButton(
                    label = "Pair this phone",
                    enabled = consented && sendable != null && configured,
                    loading = state is PairState.Working,
                    onClick = {
                        val toSend = sendable ?: return@PdPrimaryButton
                        state = PairState.Working
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { pairDevice(context, toSend, consented) }
                            state = result
                            // Switch screens immediately; waiting for the next launch is what
                            // made a successful pairing look like a failure.
                            (result as? PairState.Done)?.let { onPaired(it.enrollment) }
                        }
                    },
                )
            }

            when (val current = state) {
                is PairState.Done ->
                    Text(
                        "Paired. This phone is part of the family now, and the parent can see what it records. " +
                            "Recording starts on the next sync.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                is PairState.Failed ->
                    Text(
                        current.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                else -> Unit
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
            TextAction(label = "Moving to a new phone? Restore or export a diary") {
                showTransfer = true
            }
        }
    }
}

/**
 * Everything that belongs to moving a diary between phones, kept off the setup screen.
 *
 * The rule this encodes: a screen a worried parent reaches while holding someone else's
 * phone should ask for one thing. Restore codes, exports and build-signing explanations
 * are real and necessary — they are simply not that thing.
 */
@Composable
private fun TransferScreen(onBack: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionHeading(text = "Moving to a new phone")
        Text(
            "Restore a diary from another phone, or export this one before you uninstall.",
            style = MaterialTheme.typography.bodySmall,
        )
        BackupSection()
        TextAction(label = "Back to setup", onClick = onBack)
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
private fun BackupSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Restore belongs to onboarding: a paired phone has live state to protect.
    val paired = remember { DeviceStore(context).load() != null }
    var restoreCode by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    var keepExisting by remember { mutableStateOf(false) }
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
            if (uri != null) {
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
                                        if (result.deviceRestored) append(", device identity included")
                                    },
                                )
                            },
                            // A platform message read aloud is "open failed: EACCES", so the
                            // export table phrases it before the live region speaks it.
                            onFailure = { BackupNotice.failed(ErrorText.forExport(it)) },
                        )
                }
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
                                    if (result.deviceRestored) {
                                        "Restored. This phone keeps its identity — sync will resume."
                                    } else {
                                        "Settings restored, but no device identity was in that backup. Pair again."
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
        TextAction(label = "Moving to a new phone") { showBuildTools = true }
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
            "This phone is already set up, so restore is not offered here. To move a " +
                "diary onto this phone, uninstall and reinstall it first: restore is an " +
                "onboarding step, and overwriting a live device is how it ends up half " +
                "one thing and half another.",
            style = MaterialTheme.typography.bodySmall,
        )
    } else {
        // The field carries the masking, the keyboard and the hint about what a code looks
        // like; the words about what a code *means* stay here, on the screen.
        RestoreCodeField(
            value = restoreCode,
            onValueChange = { restoreCode = it },
            enabled = !busy,
        )
        Text(
            "Restoring needs a one-time code from the parent portal. It is spent on use, " +
                "and nothing about it is stored on this phone — there is no PIN to reuse.",
            style = MaterialTheme.typography.bodySmall,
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
        PrimaryAction(label = "Export backup", enabled = !busy, onClick = { confirmClear = true })
        if (!paired) {
            PrimaryAction(
                label = "Import backup",
                enabled = !busy && restoreCode.isNotBlank(),
                onClick = { openDocument.launch(arrayOf("*/*")) },
            )
        }
    }

    if (!paired) {
        // One control rather than a tick beside a sentence: the sentence is what the
        // choice means, so it is part of the target, and the row carries the 48dp floor.
        BackupChoiceRow(
            label = "Keep what is already on this phone (not recommended)",
            checked = keepExisting,
            enabled = !busy,
            onCheckedChange = { keepExisting = it },
        )
        if (keepExisting) {
            // The consequence of a choice the person just made, so it interrupts rather
            // than waiting to be swiped to — this is the one option that can leave a phone
            // holding two phones' state.
            BackupNoticeLine(
                notice =
                    BackupNotice.warning(
                        "Import will merge the backup into this phone's current data. Two devices' " +
                            "state merged is a device that is neither.",
                    ),
            )
        } else {
            Text(
                "Import clears this phone first, then writes the backup: the default.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Export and clear this phone?") },
            text = {
                Text(
                    "The backup will be written and registered, then this phone's diary " +
                        "is erased and its pairing removed. If the export fails, nothing " +
                        "is cleared.",
                )
            },
            confirmButton = {
                // Destructive, and drawn as such: the one control that erases this phone must
                // not look like the quiet link that opens a settings page.
                PdDangerButton(label = "Export and clear") {
                    confirmClear = false
                    createDocument.launch("phone-diary-backup.pdb")
                }
            },
            dismissButton = {
                TextAction(label = "Cancel") { confirmClear = false }
            },
        )
    }

    // Progress, the result and the refusal in one line, as a live region: a person who
    // cannot see the spinner is not left in silence while a whole diary moves.
    BackupNoticeLine(notice = notice)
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
                val stamp = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    records.take(30).forEach { record ->
                        // The label already says what happened ("Browser", "Approximate
                        // location"), so repeating the category on every row adds noise
                        // without information — the counts above are where categories live.
                        val what = record.label.ifBlank { CaptureLog.word(record.type) }
                        val verb = CaptureLog.verb(record.type)
                        Text(
                            "${stamp.format(Date(record.at))}  ${if (verb.isBlank()) what else "$verb $what"}",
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
    onPairAgain: () -> Unit = {},
    /** The pass wrote a new enrollment; the caller owns the state the header reads. */
    onCheckedIn: (Enrollment) -> Unit = {},
) {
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

        // The surfaces below the six cards are their own thing and own their own drawing:
        // device management is a status list, consent is a section of consent cards, and the
        // backup/transfer flow arrives from `W02-26`.
        DeviceOwnerStatusScreen()
        ConsentAccessSection(enrollment)

        if (blocking) {
            PrimaryAction(label = "Pair this phone again", onClick = onPairAgain)
        }

        // Without this, a phone whose family was removed or reset keeps a session that
        // fails every call, and the only way out the app offered was uninstalling it —
        // which erases a diary that may not have been exported.
        var confirming by remember { mutableStateOf(false) }
        if (confirming) {
            AlertDialog(
                onDismissRequest = { confirming = false },
                title = { Text("Pair this phone again?") },
                text = {
                    Text(
                        "This forgets what is stored on this phone and takes you back to " +
                            "setup, where you enter a new code. Anything not exported is lost.",
                    )
                },
                confirmButton = {
                    TextAction(label = "Pair again") {
                        confirming = false
                        onPairAgain()
                    }
                },
                dismissButton = {
                    TextAction(label = "Keep this phone") { confirming = false }
                },
            )
        }
        TextAction(label = "Pair this phone again") { confirming = true }

        Spacer(Modifier.height(4.dp))
        BackupSection()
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
                                DeviceStore(context).save(enrollment.copy(deviceName = name.trim()))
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
                    saving = false
                }
            },
        )
        if (saveState.isNotBlank()) {
            PdCalloutBox(
                sentence = saveState,
                tone = if (saved) PdBadgeTone.Ok else PdBadgeTone.Bad,
                announce = true,
            )
        }
    }
}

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
    var pendingRows by remember { mutableStateOf<List<ExportRow>?>(null) }
    val saveCopy =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/csv"),
        ) { uri ->
            val rows = pendingRows
            pendingRows = null
            if (uri == null || rows == null) return@rememberLauncherForActivityResult
            exportNotice = BackupNotice.working("Saving your copy…")
            scope.launch {
                exportNotice =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val now =
                                java.time.Instant
                                    .now()
                                    .toString()
                            val text = DeviceExport.build(rows, enrollment.deviceId, "all", now)
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(text.toByteArray(Charsets.UTF_8))
                            } ?: error("that file could not be opened")
                            BackupNotice.calm("Saved ${rows.size} entries to the file you chose.")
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
                                api.exportDeviceEvents()
                            }
                        }
                    outcome.fold(
                        onSuccess = { rows ->
                            pendingRows = rows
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
        Text(
            // "checksum" is a word for the person who writes the file, not the one holding
            // the phone: say what it does instead of what it is called.
            "A file with everything this phone has sent, in the same shape your family " +
                "can download. The first line is a kind of fingerprint, so you can tell " +
                "whether anyone changed the file after you saved it.",
            style = MaterialTheme.typography.bodySmall,
        )
        // The child's copy is a transfer like any other: a failure has to be heard rather
        // than found.
        BackupNoticeLine(notice = exportNotice)
    }
}

/**
 * What this phone calls itself before anyone renames it. `Build.MODEL` is the name the
 * parent already uses ("Pixel 7a"); the old hardcoded "Android phone" meant a family
 * with two children could not tell the two phones apart in the portal.
 */
internal fun defaultDeviceName(model: String? = Build.MODEL): String {
    val trimmed = model?.trim().orEmpty()
    return if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true)) {
        "Android phone"
    } else {
        trimmed
    }
}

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
            PairState.Failed(ErrorText.forPairing(error))
        },
    )
