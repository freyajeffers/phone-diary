package com.jeffers.phonediary

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.consent.ConsentCoordinator
import com.jeffers.phonediary.consent.ConsentGrantController
import com.jeffers.phonediary.consent.ConsentPermissionPlan
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.consent.ConsentSyncResult
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorTextUserErrorMapper
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.device.CapabilityReporter
import com.jeffers.phonediary.ui.AsyncStateContainer
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdConsentCard
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.SectionHeading
import com.jeffers.phonediary.ui.TextAction
import com.jeffers.phonediary.ui.UiAsyncState
import com.jeffers.phonediary.ui.UserErrorMapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** The one capability state that means Android reports the access as granted. */
private const val CAPABILITY_GRANTED = "granted"
private const val CAPABILITY_UNAVAILABLE = "unavailable"

private const val CONSENT_LOAD_FAILURE =
    "Collection access is temporarily unavailable. The phone will not treat a failed check as consent; " +
        "try again in a moment."

private data class ConsentRow(
    val category: String,
    val label: String,
    val description: String,
    val capability: String,
    val capabilityState: String,
    val optedIn: Boolean,
    val serverEnabled: Boolean,
    val settingsAction: String?,
)

/**
 * One answer to an action: the sentence, and how loudly it should be said.
 *
 * The tone travels with the sentence rather than being decided where it is drawn, because
 * both are the same fact about the same event and only the code that produced the answer
 * knows which it is: an enable that was refused is a failure, while a disclosure that was
 * accepted but whose follow-up sync has not landed yet is not — it is an acceptance with a
 * note attached. Before this, both were a paragraph in the error colour, and the reassuring
 * one shouted.
 */
private data class ConsentNotice(
    val sentence: String,
    val tone: PdBadgeTone,
) {
    companion object {
        /**
         * The answer when an enable did not happen, or null when there is nothing to say.
         *
         * [consentSyncFeedback] is silent for a category the server did record, so the
         * nullability is settled here rather than at each of the three call sites — where the
         * `?.let` it used to take was also a branch against the section's own complexity
         * budget, a cost with nothing to do with what the sentence says.
         */
        fun failed(sentence: String?): ConsentNotice? = sentence?.let { ConsentNotice(it, PdBadgeTone.Bad) }

        /** The answer when it did happen, with a note attached. */
        fun accepted(sentence: String): ConsentNotice = ConsentNotice(sentence, PdBadgeTone.Ok)
    }
}

internal fun shouldShowGlobalConsentCard(globalConsentAccepted: Boolean): Boolean = !globalConsentAccepted

internal fun consentSyncFeedback(
    category: String,
    result: Result<ConsentSyncResult>,
): String? {
    val sync =
        result.getOrNull()
            ?: return "Phone Diary could not enable this category. Check the connection and try again."
    return when {
        sync.blockedByGlobalConsent ->
            "Accept the phone's collection disclosure before enabling categories."
        category in sync.recorded -> null
        category in sync.pendingPermission ->
            "Android access is still required before this category can be enabled."
        category in sync.skippedOptIn ->
            "Choose Enable collection to opt in to this category."
        else ->
            "Phone Diary could not enable this category. Check the connection and try again."
    }
}

private val CONSENT_LABELS =
    mapOf(
        "usage" to ("App usage" to "Which apps are in the foreground and for how long."),
        "screen" to ("Screen on and off" to "When the screen turns on, off, locks, and unlocks."),
        "notifications" to ("Notification activity" to "Which apps post notifications, without their words."),
        "notification_text" to ("Notification text/content" to "Notification words, only with this separate opt-in."),
        "location" to ("Approximate location" to "A coarse location when the family's policy asks for it."),
        "location_precise" to
            ("Precise location (GPS-level detail)" to "More exact location, off until explicitly enabled."),
        "location_coarse" to
            ("Coarse location" to "General area for family place profiles, without GPS-level precision."),
        "screen_text" to
            (
                "Text and still screenshots of the screen" to
                    "A short unredacted text excerpt (including visible password fields) and a " +
                    "low-resolution still WebP screenshot, never continuous video."
            ),
        ConsentPreferences.CATEGORY_SMS_METADATA to
            (
                "Text message envelope and thread metadata" to
                    "Sender and recipient, timestamps, a normalized address, and thread ID " +
                    "for texts you send or receive. Message body content is not included; " +
                    "crisis numbers are never collected."
            ),
        ConsentPreferences.CATEGORY_SMS_TEXT to
            (
                "Text message body content" to
                    "The words in your messages, including message body content. This is more sensitive than " +
                    "envelope and thread metadata and is off until you explicitly enable it. Crisis numbers and " +
                    "one-time codes are excluded."
            ),
        // The metadata boundary is the sentence, not a footnote: this category reads the
        // shape of a file (its name and where it lives) and never opens it past a short
        // head sample. A child deciding this one is deciding whether her family may see
        // *what* is on her phone, not *what is in* it.
        ConsentPreferences.CATEGORY_FILE_SYSTEM to
            (
                "File details (metadata only)" to
                    "File names, paths, sizes, types and modification times for the files in shared " +
                    "storage, Downloads, Documents and the media collections. File contents are never read or sent."
            ),
    )

/**
 * Parent/child-visible capability and consent controls for categories in the current policy.
 *
 * Android settings are opened only after the person chooses a category. Returning from the
 * settings screen re-reads the platform state and then attempts the authenticated consent RPC;
 * the UI never treats an intent result or a local checkbox as proof of a grant.
 */
@Composable
fun ConsentAccessSection(
    enrollment: Enrollment,
    errorMapper: UserErrorMapper = ErrorTextUserErrorMapper,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var state by remember { mutableStateOf<UiAsyncState<List<ConsentRow>>>(UiAsyncState.Loading) }
    var globalConsentAccepted by
        remember { mutableStateOf(ConsentPreferences(context).hasCurrentGlobalDisclosure()) }
    var disclosureBusy by remember { mutableStateOf(false) }
    var busyCategory by remember { mutableStateOf<String?>(null) }
    var actionNotice by remember { mutableStateOf<ConsentNotice?>(null) }
    var pendingPermissionCategory by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        state = UiAsyncState.Loading
        scope.launch {
            val refreshed =
                withContext(Dispatchers.IO) {
                    loadConsentRows(context, enrollment, errorMapper)
                }
            state = refreshed
        }
    }

    fun acceptGlobalConsent() {
        if (disclosureBusy) return
        ConsentPreferences(context).setGlobalConsentAccepted(true)
        globalConsentAccepted = true
        actionNotice = null
        disclosureBusy = true
        scope.launch {
            val result =
                withContext(Dispatchers.IO) {
                    runCatching {
                        ConsentCoordinator.syncRequiredCategories(
                            context,
                            authenticatedApi(context, enrollment),
                            PolicyStore(context),
                        )
                    }
                }
            if (result.isFailure) {
                // Accepted is the news; the unsynced categories are the note. Saying that in
                // the failure tone is how a success came to look like a refusal.
                actionNotice =
                    ConsentNotice.accepted(
                        "Disclosure accepted on this phone. Category consent will sync when " +
                            "the connection is available.",
                    )
                android.util.Log.e("PD_CONSENT", "disclosure follow-up sync failed", result.exceptionOrNull())
            }
            disclosureBusy = false
            refresh()
        }
    }

    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val category = pendingPermissionCategory
            pendingPermissionCategory = null
            scope.launch {
                val result =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            ConsentCoordinator.syncRequiredCategories(
                                context,
                                authenticatedApi(context, enrollment),
                                PolicyStore(context),
                            )
                        }
                    }
                if (category != null) {
                    actionNotice = ConsentNotice.failed(consentSyncFeedback(category, result))
                }
                if (result.isFailure) {
                    android.util.Log.e("PD_CONSENT", "permission follow-up sync failed", result.exceptionOrNull())
                }
                refresh()
            }
        }

    fun enable(category: String) {
        enableConsentCategory(
            context = context,
            enrollment = enrollment,
            category = category,
            rows = state.dataOrNull().orEmpty(),
            scope = scope,
            launchPermission = { missing ->
                pendingPermissionCategory = category
                permissionLauncher.launch(missing)
            },
            setPendingPermissionCategory = { pendingPermissionCategory = it },
            setActionNotice = { actionNotice = it },
            setBusyCategory = { busyCategory = it },
            refresh = ::refresh,
        )
    }

    /**
     * Stops a category on this phone, with no one's permission (R10-ADV8-02).
     *
     * No network call: a stop that had to reach the server first would keep recording for as
     * long as the connection was down, which is the version of revocation a parent benefits
     * from and a child does not. [ConsentPreferences.revoke] writes the local opt-in off and
     * the receipt, and every collector reads it through `CollectionGate` before it reads
     * anything.
     */
    fun stopLocally(category: String) {
        actionNotice = null
        ConsentPreferences(context).revoke(category)
        actionNotice = ConsentNotice(LOCAL_STOP_NOTICE, PdBadgeTone.Ok)
        refresh()
    }

    LaunchedEffect(enrollment.deviceId) { refresh() }
    DisposableEffect(lifecycleOwner, enrollment.deviceId) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    scope.launch {
                        val category = pendingPermissionCategory
                        val result =
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    ConsentCoordinator.syncRequiredCategories(
                                        context,
                                        authenticatedApi(context, enrollment),
                                        PolicyStore(context),
                                    )
                                }
                            }
                        pendingPermissionCategory = null
                        if (category != null) {
                            actionNotice = ConsentNotice.failed(consentSyncFeedback(category, result))
                        }
                        if (result.isFailure) {
                            android.util.Log.e("PD_CONSENT", "resume sync failed", result.exceptionOrNull())
                        }
                        refresh()
                    }
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeading(text = "Collection access")
        Text(
            "A family policy can ask for a category, but this phone records it only after " +
                "the child opts in and Android reports the matching access as granted. SMS " +
                "envelope metadata and message body content are separate decisions; the body " +
                "is the more sensitive choice. Notification text and precise location are off " +
                "by default, and opting in can be taken back on this phone at any time.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (shouldShowGlobalConsentCard(globalConsentAccepted)) {
            GlobalConsentCard(
                busy = disclosureBusy,
                onAccept = ::acceptGlobalConsent,
            )
        }
        actionNotice?.let { notice ->
            // The answer to an enable, in the tone the answer carries, and announced: it
            // appears while the eye is still on the button that produced it, so a sentence
            // that merely appears is never heard.
            PdCalloutBox(sentence = notice.sentence, tone = notice.tone, announce = true)
        }
        // Loading shows CalmSkeleton, a failed read shows a callout with Retry, and the
        // empty message appears only after a successful empty load.
        AsyncStateContainer(
            state = state,
            loadingLabel = "Checking collection access",
            onRetry = ::refresh,
            errorContent = { error ->
                val message = error.message
                Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm)) {
                    PdCalloutBox(sentence = message, tone = error.tone, announce = true)
                    PdSecondaryButton(
                        label = stringResource(com.jeffers.phonediary.ui.R.string.async_action_retry),
                        onClick = ::refresh,
                    )
                }
            },
            emptyContent = {
                Text(
                    "The parent has not asked this phone to collect an optional category yet.",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
        ) { rows ->
            rows.forEach { row ->
                ConsentCategoryRow(
                    row = row,
                    busy = busyCategory == row.category,
                    // One sync at a time: while a category is being enabled the other rows wait
                    // rather than racing a second grant into the same RPC.
                    enabled = busyCategory == null,
                    onEnable = { enable(row.category) },
                    onStop = { stopLocally(row.category) },
                )
            }
        }
    }
}

private fun enableConsentCategory(
    context: Context,
    enrollment: Enrollment,
    category: String,
    rows: List<ConsentRow>,
    scope: CoroutineScope,
    launchPermission: (Array<String>) -> Unit,
    setPendingPermissionCategory: (String?) -> Unit,
    setActionNotice: (ConsentNotice?) -> Unit,
    setBusyCategory: (String?) -> Unit,
    refresh: () -> Unit,
) {
    val plan = runCatching { ConsentPermissionPlan.forCategory(category) }.getOrNull() ?: return
    setActionNotice(null)
    val preferences = ConsentPreferences(context)
    val alreadyOptedIn = preferences.categoryOptedIn(category)

    // Device-owner grants are only allowed for a category that this phone already opted into.
    // A click on "Allow in Android" must never turn into consent as a side effect.
    if (alreadyOptedIn) {
        runCatching {
            ConsentGrantController.grantRuntimePermissionsIfOwner(context, setOf(category))
        }
    }
    val missing =
        plan.requiredRuntimePermissions.filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }
    if (missing.isNotEmpty()) {
        val capabilityState = rows.firstOrNull { it.category == category }?.capabilityState
        if (capabilityState == CAPABILITY_UNAVAILABLE) {
            setActionNotice(
                ConsentNotice.failed(
                    if (category == ConsentPreferences.CATEGORY_CALL_LOG) {
                        context.getString(R.string.consent_call_log_unavailable)
                    } else {
                        context.getString(R.string.consent_permission_unavailable)
                    },
                ),
            )
            return
        }
        val request = runCatching { launchPermission(missing.toTypedArray()) }
        if (request.isFailure) {
            setPendingPermissionCategory(null)
            setActionNotice(
                ConsentNotice.failed(
                    if (category == ConsentPreferences.CATEGORY_CALL_LOG) {
                        context.getString(R.string.consent_call_log_request_failed)
                    } else {
                        context.getString(R.string.consent_permission_request_failed)
                    },
                ),
            )
        }
        // Runtime permission is an independent decision. Consent is persisted only in the
        // no-missing-permissions branch below, after this request has completed successfully
        // or was not needed.
        return
    }

    if (!alreadyOptedIn) {
        preferences.setCategoryOptedIn(category, source = "settings")
    }
    if (
        plan.settingsAction != null &&
        rows.firstOrNull { it.category == category }?.capabilityState != CAPABILITY_GRANTED
    ) {
        val opened = ConsentSettingsLauncher.open(context, category, plan.settingsAction)
        setPendingPermissionCategory(category.takeIf { opened })
        setActionNotice(ConsentNotice.failed(ConsentSettingsLauncher.failureMessage(opened)))
        return
    }
    setBusyCategory(category)
    scope.launch {
        val result =
            withContext(Dispatchers.IO) {
                runCatching {
                    val api = authenticatedApi(context, enrollment)
                    ConsentCoordinator.syncRequiredCategories(context, api, PolicyStore(context))
                }
            }
        setActionNotice(ConsentNotice.failed(consentSyncFeedback(category, result)))
        if (result.isFailure) {
            android.util.Log.e("PD_CONSENT", "enable sync failed for $category", result.exceptionOrNull())
        }
        setBusyCategory(null)
        refresh()
    }
}

/**
 * One category, and the two decisions that are deliberately not the same decision.
 *
 * Split out of the section for two reasons: the section is already a long account of reading
 * state, and the pair is a contract in itself — one forward action that needs the family, one
 * local stop that does not (R10-ADV8-02). Keeping them adjacent and separate is what stops
 * either rule being satisfied by accident of the other.
 */
@Composable
private fun ConsentCategoryRow(
    row: ConsentRow,
    busy: Boolean,
    enabled: Boolean,
    onEnable: () -> Unit,
    onStop: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
        PdConsentCard(
            title = row.label,
            body = row.description,
            status = statusText(row),
            // "Enabled" is the whole sentence's meaning: this phone opted in, the server
            // recorded it and Android reports the access. The tick is the same fact, drawn.
            checked =
                row.optedIn && row.serverEnabled && row.capabilityState == CAPABILITY_GRANTED,
            actionLabel =
                consentActionLabels(
                    serverEnabled = row.serverEnabled,
                    optedIn = row.optedIn,
                    capabilityState = row.capabilityState,
                ).firstOrNull(),
            busy = busy,
            enabled = enabled,
            onAction = onEnable,
        )
        if (localStopOffered(row.optedIn)) {
            TextAction(label = LOCAL_STOP_LABEL, onClick = onStop)
        }
    }
}

/**
 * The v0.5.4 disclosure-acceptance card, drawn as the kit's consent card.
 *
 * It is a consent card rather than a tinted notice because what it asks for *is* consent,
 * and drawing it the same way as the categories below it says the honest thing: this is the
 * same decision, one step earlier. One forward action — accept — and nothing that takes the
 * disclosure back, which is v0.5.6's one-way consent expressed as layout rather than as copy
 * (the server refuses a revocation outright, so a control here could not be honoured).
 *
 * The card only renders before the disclosure is accepted, so its state line is always the
 * same fact and never a tick.
 */
@Composable
private fun GlobalConsentCard(
    busy: Boolean,
    onAccept: () -> Unit,
) {
    PdConsentCard(
        title = "Review collection disclosure",
        body =
            "This phone will record only the categories shown above and share them with the " +
                "family. The disclosure itself is accepted once; the categories below are the " +
                "decisions that can be stopped again from this phone.",
        status = "Not accepted yet. Nothing is collected until you accept.",
        actionLabel = if (busy) "Saving disclosure…" else "Accept disclosure",
        busy = busy,
        onAction = onAccept,
    )
}

private fun statusText(row: ConsentRow): String =
    when {
        row.optedIn && row.serverEnabled && row.capabilityState == CAPABILITY_GRANTED ->
            "Enabled on this phone and recorded by the server."
        // The phone's own switch, not the app's permission: "waiting for Android access"
        // sent a child back to the permission prompt that already said allowed.
        row.capabilityState == CAPABILITY_UNAVAILABLE ->
            if (row.category == ConsentPreferences.CATEGORY_CALL_LOG) {
                "Call log access is unavailable on this device. Android cannot request it here."
            } else {
                "Android's ${capabilitySettingName(row)} switch is off for the whole phone. " +
                    "Turn it on in Settings, then come back to this screen."
            }
        row.optedIn && row.capabilityState != CAPABILITY_GRANTED ->
            "Waiting for Android ${capabilitySettingName(row)} access."
        row.capabilityState == CAPABILITY_GRANTED ->
            "Android access is granted; collection is not enabled until you choose Enable."
        else -> "Not enabled."
    }

private fun capabilitySettingName(row: ConsentRow): String =
    when (row.capability) {
        "usage_access" -> "Usage Access"
        "accessibility" -> "Accessibility"
        "notification_access" -> "Notification Listener"
        "location", "location_precise" -> "location"
        "call_log" -> "Call Log"
        "sms" -> "SMS"
        // The card's own title already says "File access is off"; naming the permission
        // again would be the same fact twice in one screen.
        "file_system" -> "file access"
        else -> "required"
    }

private fun authenticatedApi(
    context: Context,
    enrollment: Enrollment,
): PhoneDiaryApi =
    PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY).also {
        it.restoreSession(enrollment.toSession())
        it.persistSessionTo(DeviceStore(context))
    }

private fun loadConsentRows(
    context: Context,
    enrollment: Enrollment,
    errorMapper: UserErrorMapper,
): UiAsyncState<List<ConsentRow>> =
    runCatching {
        val required = PolicyStore(context).requiredCategories().toList().sorted()
        if (required.isEmpty()) return UiAsyncState.Empty
        val api = authenticatedApi(context, enrollment)
        val capabilities = CapabilityReporter.snapshot(context)
        val states = capabilityStates(capabilities)
        val callLogState =
            runCatching {
                val available = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
                val granted =
                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
                        PackageManager.PERMISSION_GRANTED
                when {
                    !available -> CAPABILITY_UNAVAILABLE
                    granted -> CAPABILITY_GRANTED
                    else -> "denied"
                }
            }.getOrDefault("denied")
        val current = api.currentConsents()
        val preferences = ConsentPreferences(context)
        val rows =
            required.mapNotNull { category ->
                val plan =
                    runCatching { ConsentPermissionPlan.forCategory(category) }
                        .getOrNull()
                        ?: return@mapNotNull null
                val copy =
                    if (category == ConsentPreferences.CATEGORY_CALL_LOG) {
                        context.getString(R.string.consent_call_log_label) to
                            context.getString(R.string.consent_call_log_description)
                    } else {
                        CONSENT_LABELS[category] ?: (category to "This category is not described by this build.")
                    }
                ConsentRow(
                    category = category,
                    label = copy.first,
                    description = copy.second,
                    capability = plan.capability,
                    capabilityState =
                        if (category == ConsentPreferences.CATEGORY_CALL_LOG) {
                            callLogState
                        } else {
                            states[plan.capability] ?: "denied"
                        },
                    optedIn = preferences.categoryOptedIn(category),
                    serverEnabled = current[category] == true,
                    settingsAction = plan.settingsAction,
                )
            }
        if (rows.isEmpty()) UiAsyncState.Empty else UiAsyncState.Content(rows)
    }.getOrElse { error ->
        UiAsyncState.Error(
            message = errorMapper.message(error, CONSENT_LOAD_FAILURE),
            tone = PdBadgeTone.Bad,
        )
    }

private fun capabilityStates(snapshot: JsonArray): Map<String, String> =
    snapshot
        .mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val capability = item["capability"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val state = item["state"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            capability to state
        }.toMap()
