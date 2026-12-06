package com.jeffers.phonediary

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.device.CapabilityReporter
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.SectionHeading
import com.jeffers.phonediary.ui.SummaryBlock
import com.jeffers.phonediary.ui.WarmPaperCard
import com.jeffers.phonediary.ui.summarySpeech
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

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

private data class ConsentRowsState(
    val rows: List<ConsentRow>,
    val error: String? = null,
)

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
        "screen_text" to
            ("Text visible on the screen" to "A short text excerpt, never password fields or a screen recording."),
    )

/**
 * Parent/child-visible capability and consent controls for categories in the current policy.
 *
 * Android settings are opened only after the person chooses a category. Returning from the
 * settings screen re-reads the platform state and then attempts the authenticated consent RPC;
 * the UI never treats an intent result or a local checkbox as proof of a grant.
 */
@Composable
fun ConsentAccessSection(enrollment: Enrollment) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var state by remember { mutableStateOf(ConsentRowsState(emptyList())) }
    var globalConsentAccepted by
        remember { mutableStateOf(ConsentPreferences(context).globalConsentAccepted()) }
    var disclosureBusy by remember { mutableStateOf(false) }
    var busyCategory by remember { mutableStateOf<String?>(null) }
    var actionMessage by remember { mutableStateOf<String?>(null) }
    var pendingPermissionCategory by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        scope.launch {
            val refreshed =
                withContext(Dispatchers.IO) {
                    loadConsentRows(context, enrollment)
                }
            state = refreshed
        }
    }

    fun acceptGlobalConsent() {
        if (disclosureBusy) return
        ConsentPreferences(context).setGlobalConsentAccepted(true)
        globalConsentAccepted = true
        actionMessage = null
        disclosureBusy = true
        scope.launch {
            val result =
                withContext(Dispatchers.IO) {
                    runCatching {
                        ConsentCoordinator.syncRequiredCategories(
                            context,
                            authenticatedApi(enrollment),
                            PolicyStore(context),
                        )
                    }
                }
            if (result.isFailure) {
                actionMessage =
                    "Disclosure accepted on this phone. Category consent will sync when the connection is available."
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
                                authenticatedApi(enrollment),
                                PolicyStore(context),
                            )
                        }
                    }
                if (category != null) {
                    actionMessage = consentSyncFeedback(category, result)
                }
                if (result.isFailure) {
                    android.util.Log.e("PD_CONSENT", "permission follow-up sync failed", result.exceptionOrNull())
                }
                refresh()
            }
        }

    fun enable(category: String) {
        val plan = runCatching { ConsentPermissionPlan.forCategory(category) }.getOrNull() ?: return
        actionMessage = null
        val preferences = ConsentPreferences(context)
        preferences.setCategoryOptedIn(category, source = "settings")
        ConsentGrantController.grantRuntimePermissionsIfOwner(context, setOf(category))
        val missing =
            plan.requiredRuntimePermissions.filter { permission ->
                ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
            }
        if (missing.isNotEmpty()) {
            pendingPermissionCategory = category
            permissionLauncher.launch(missing.toTypedArray())
            return
        }
        if (plan.settingsAction != null && !isCapabilityGranted(state.rows, category)) {
            pendingPermissionCategory = category
            context.startActivity(Intent(plan.settingsAction))
            return
        }
        busyCategory = category
        scope.launch {
            val result =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val api = authenticatedApi(enrollment)
                        ConsentCoordinator.syncRequiredCategories(context, api, PolicyStore(context))
                    }
                }
            actionMessage = consentSyncFeedback(category, result)
            if (result.isFailure) {
                android.util.Log.e("PD_CONSENT", "enable sync failed for $category", result.exceptionOrNull())
            }
            busyCategory = null
            refresh()
        }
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
                                        authenticatedApi(enrollment),
                                        PolicyStore(context),
                                    )
                                }
                            }
                        pendingPermissionCategory = null
                        if (category != null) {
                            actionMessage = consentSyncFeedback(category, result)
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
                "the child opts in and Android reports the matching access as granted. " +
                "Notification text and precise location are off by default.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (shouldShowGlobalConsentCard(globalConsentAccepted)) {
            GlobalConsentCard(
                busy = disclosureBusy,
                onAccept = ::acceptGlobalConsent,
            )
        }
        state.error?.let { message ->
            Text(message, style = MaterialTheme.typography.bodySmall)
        }
        actionMessage?.let { message ->
            Text(
                message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (state.rows.isEmpty() && state.error == null) {
            Text(
                "The parent has not asked this phone to collect an optional category yet.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        state.rows.forEach { row ->
            ConsentRowCard(
                row = row,
                busy = busyCategory != null,
                onEnable = ::enable,
            )
        }
    }
}

@Composable
private fun GlobalConsentCard(
    busy: Boolean,
    onAccept: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SectionHeading(
                text = "Review collection disclosure",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
                "This phone will record only the categories shown above and share them with " +
                    "the family. Collection consent is one-way in this app. Nothing is enabled by " +
                    "this card until you choose the button below.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            // The one action here is forward: accept, or accept and wait. There is no
            // counterpart that takes the disclosure back (v0.5.6's one-way consent).
            PrimaryAction(
                label = if (busy) "Saving disclosure…" else "Accept disclosure",
                enabled = !busy,
                onClick = onAccept,
            )
        }
    }
}

@Composable
private fun ConsentRowCard(
    row: ConsentRow,
    busy: Boolean,
    onEnable: (String) -> Unit,
) {
    WarmPaperCard {
        // One swipe per category rather than three. The name, what it records and where it
        // stands are one fact; as three separate focus stops the status arrives after the
        // listener has already moved on. The sentence is built from the same strings the
        // block draws, so the spoken and the visible one cannot drift.
        SummaryBlock(speech = summarySpeech(row.label, row.description, statusText(row))) {
            Text(row.label, style = MaterialTheme.typography.bodyLarge)
            Text(
                row.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                statusText(row),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Forward-only: `consentActionLabels` can name the action that enables a
            // category, never one that takes consent back. The server refuses the
            // revocation outright, so a switch here would be a control it cannot honour.
            consentActionLabels(
                serverEnabled = row.serverEnabled,
                optedIn = row.optedIn,
                capabilityState = row.capabilityState,
            ).forEach { actionLabel ->
                PrimaryAction(
                    label = actionLabel,
                    enabled = !busy,
                    onClick = { onEnable(row.category) },
                )
            }
        }
    }
}

private fun statusText(row: ConsentRow): String =
    when {
        row.serverEnabled && row.capabilityState == "granted" ->
            "Enabled on this phone and recorded by the server."
        // The phone's own switch, not the app's permission: "waiting for Android access"
        // sent a child back to the permission prompt that already said allowed.
        row.capabilityState == "unavailable" ->
            "Android's ${capabilitySettingName(row)} switch is off for the whole phone. " +
                "Turn it on in Settings, then come back to this screen."
        row.optedIn && row.capabilityState != "granted" ->
            "Waiting for Android ${capabilitySettingName(row)} access."
        row.capabilityState == "granted" ->
            "Android access is granted; collection is not enabled until you choose Enable."
        else -> "Not enabled."
    }

private fun capabilitySettingName(row: ConsentRow): String =
    when (row.capability) {
        "usage_access" -> "Usage Access"
        "accessibility" -> "Accessibility"
        "notification_access" -> "Notification Listener"
        "location", "location_precise" -> "location"
        else -> "required"
    }

private fun isCapabilityGranted(
    rows: List<ConsentRow>,
    category: String,
): Boolean = rows.firstOrNull { it.category == category }?.capabilityState == "granted"

private fun authenticatedApi(enrollment: Enrollment): PhoneDiaryApi =
    PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY).also {
        it.restoreSession(enrollment.toSession())
    }

private fun loadConsentRows(
    context: Context,
    enrollment: Enrollment,
): ConsentRowsState =
    runCatching {
        val required = PolicyStore(context).requiredCategories().toList().sorted()
        if (required.isEmpty()) return ConsentRowsState(emptyList())
        val api = authenticatedApi(enrollment)
        val capabilities = CapabilityReporter.snapshot(context)
        val states = capabilityStates(capabilities)
        val current = api.currentConsents()
        val preferences = ConsentPreferences(context)
        ConsentRowsState(
            required.mapNotNull { category ->
                val plan =
                    runCatching { ConsentPermissionPlan.forCategory(category) }
                        .getOrNull()
                        ?: return@mapNotNull null
                val copy =
                    CONSENT_LABELS[category]
                        ?: (category to "This category is not described by this build.")
                ConsentRow(
                    category = category,
                    label = copy.first,
                    description = copy.second,
                    capability = plan.capability,
                    capabilityState = states[plan.capability] ?: "denied",
                    optedIn = preferences.categoryOptedIn(category),
                    serverEnabled = current[category] == true,
                    settingsAction = plan.settingsAction,
                )
            },
        )
    }.getOrElse {
        ConsentRowsState(
            emptyList(),
            "Collection access is temporarily unavailable. The phone will not treat a failed check as consent; " +
                "try again after the next sync.",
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
