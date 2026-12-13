package com.jeffers.phonediary.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.admin.DeviceOwnerStatusReader
import com.jeffers.phonediary.admin.DeviceOwnerStatusRefresh
import com.jeffers.phonediary.data.UpdateStatusOutcome
import com.jeffers.phonediary.data.UpdateStatusState
import com.jeffers.phonediary.ui.CalmSkeleton
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdCardColumns
import com.jeffers.phonediary.ui.PdDangerButton
import com.jeffers.phonediary.ui.PdStatusBadge
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.unavailableChecksLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private fun formatUpdateStatus(status: UpdateStatusState): String {
    val outcome =
        when (status.outcome) {
            UpdateStatusOutcome.NEVER_CHECKED -> "never checked"
            UpdateStatusOutcome.NO_UPDATE -> "no update available"
            UpdateStatusOutcome.AVAILABLE -> "update available"
            UpdateStatusOutcome.AWAITING_PARENT -> "waiting for a parent to approve the update"
            UpdateStatusOutcome.SUBMITTED -> "submitted to Android"
            UpdateStatusOutcome.USER_ACTION_REQUIRED -> "waiting for user confirmation"
            UpdateStatusOutcome.INSTALLED -> "installed"
            UpdateStatusOutcome.FAILED ->
                "failed${
                    status.detail.takeIf(String::isNotBlank)?.let { " ($it)" }.orEmpty()
                }"
            UpdateStatusOutcome.HALTED -> "halted after repeated failures"
        }
    if (status.checkedAtEpochMillis <= 0L) return outcome
    val at =
        Instant
            .ofEpochMilli(status.checkedAtEpochMillis)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
    val version =
        status.versionCode
            .takeIf { it > 0 }
            ?.let { "; version $it" }
            .orEmpty()
    return "$outcome at $at$version"
}

private fun fieldUnavailable(
    status: DeviceOwnerStatus,
    keys: Set<String>,
): Boolean =
    status.readState == DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE ||
        status.readErrors.any { error -> keys.any { key -> error == key || error.startsWith("$key:") } }

private fun verifiedText(
    status: DeviceOwnerStatus,
    keys: Set<String>,
    value: String,
    emptyValue: String,
): String = if (fieldUnavailable(status, keys)) "could not verify" else value.ifBlank { emptyValue }

private fun verifiedBoolean(
    status: DeviceOwnerStatus,
    keys: Set<String>,
    value: Boolean,
): String = if (fieldUnavailable(status, keys)) "could not verify" else value.toString()

private fun verifiedList(
    status: DeviceOwnerStatus,
    keys: Set<String>,
    value: List<String>,
    emptyValue: String,
): String = verifiedText(status, keys, value.joinToString(), emptyValue)

@Composable
internal fun OwnerStatusDetails(status: DeviceOwnerStatus) {
    // A wide window holds two of these to a row: they are one-line facts (a restriction
    // list, a boolean, a profile name) and twelve of them in a single 720dp column is a
    // column of white space to the right of each sentence. The flow keeps the declaration
    // order — a reader hears the same list on a phone and on a tablet — and a short last
    // row is left half-width rather than stretched.
    PdCardColumns {
        StatusLine(
            "Active restrictions: ${
                verifiedList(status, setOf("restrictions"), status.restrictions, "none")
            }",
        )
        StatusLine(
            "Phone Diary uninstall blocked: ${
                verifiedBoolean(status, setOf("uninstall_block"), status.uninstallBlocked)
            }",
        )
        StatusLine(
            "Phone Diary force-stop/data controls blocked: ${
                verifiedBoolean(status, setOf("user_control"), status.userControlDisabled)
            }",
        )
        StatusLine(
            "Suspended apps: ${
                verifiedList(
                    status,
                    setOf("package_inventory", "suspended"),
                    status.suspendedPackages,
                    "none",
                )
            }",
        )
        StatusLine(
            "Hidden apps: ${
                verifiedList(status, setOf("package_inventory", "hidden"), status.hiddenPackages, "none")
            }",
        )
        StatusLine(
            "Focus allowlist: ${
                verifiedList(status, setOf("lock_task"), status.lockTaskPackages, "not active")
            }",
        )
        StatusLine(
            "Private DNS: ${
                verifiedText(status, setOf("private_dns"), status.privateDns, "automatic")
            }",
        )
        StatusLine(
            "Always-on VPN: ${
                verifiedText(status, setOf("vpn"), status.vpn, "off")
            }",
        )
        StatusLine(
            "Factory reset protection accounts: ${
                if (fieldUnavailable(status, setOf("frp"))) "could not verify" else status.frpAccounts
            } configured",
        )
        StatusLine(
            "Hardening profile: ${
                if (fieldUnavailable(status, setOf("policy"))) {
                    "could not verify"
                } else {
                    status.hardeningProfile?.name?.lowercase() ?: "unknown"
                }
            }",
        )
        StatusLine(
            "Affiliation: ${
                if (fieldUnavailable(status, setOf("affiliation"))) {
                    "could not verify"
                } else if (status.affiliationVerified) {
                    "verified"
                } else {
                    "not verified"
                }
            }",
        )
        StatusLine(
            "Browser managed bundle: ${
                verifiedText(status, setOf("policy"), status.browserBundle, "none")
            }",
        )
        StatusLine(
            "Android update policy: ${
                verifiedText(status, setOf("policy"), status.updatePolicy, "automatic")
            }",
        )
        StatusLine("Last update check: ${formatUpdateStatus(status.updateStatus)}")
    }
}

/** One fact in the status wall: as wide as the wall's current column, never wider. */
@Composable
private fun FlowRowScope.StatusLine(text: String) {
    Text(text = text, modifier = Modifier.weight(1f))
}

/**
 * The local half of the unenrolment guard.
 *
 * A phone cannot stop being managed from itself. The only path is a signed, device-bound
 * command from the parent portal (`unenroll_device_owner`, applied by `CommandApplier`),
 * because a control on the managed device that removed management would be a control the
 * managed user could press — and the whole point of this phone's device-owner state is that
 * the person holding it cannot take the rules off. [AVAILABLE_LOCALLY] is a constant rather
 * than a computed value so the answer cannot drift with the phone's state: it is false for
 * every phone, always, and the card that renders the control disabled is saying so out loud
 * instead of hiding the question.
 */
internal object UnenrollGuard {
    /** False by construction: there is no local path to unenrolment, on any phone. */
    const val AVAILABLE_LOCALLY: Boolean = false

    /** Who can do it, in the words the screen uses. */
    const val EXPLANATION =
        "Only the parent portal can stop managing this phone. It sends a signed, " +
            "device-bound command; there is no local removal PIN."
}

/**
 * The guarded unenrolment control: the question answered where it is asked, and the answer
 * is no.
 *
 * The button is drawn rather than omitted because a person looking for "how do I stop this"
 * needs to see that the answer exists and is not here; a hidden control reads as a feature
 * that was forgotten. It is pinned to [UnenrollGuard.AVAILABLE_LOCALLY], so no later screen
 * can enable it by accident — the only thing that removes this phone's management is the
 * portal's own command, checked against this device's key before it is applied.
 */
@Composable
private fun GuardedUnenrollCard() {
    PdCard(title = "Stopping management") {
        Text(UnenrollGuard.EXPLANATION, style = MaterialTheme.typography.bodySmall)
        PdDangerButton(
            label = "Stop managing this phone",
            enabled = UnenrollGuard.AVAILABLE_LOCALLY,
            onClick = {},
        )
        Text(
            "Ask your parent to remove this phone from the family in the portal. The command " +
                "is checked against this phone's own key, and this phone reports the result.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
fun DeviceOwnerStatusScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(DeviceOwnerStatus.loading()) }

    fun refreshStatus() {
        scope.launch {
            status =
                withContext(Dispatchers.IO) {
                    DeviceOwnerStatusReader.read(context)
                }
        }
    }

    LaunchedEffect(lifecycleOwner, context) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                refreshStatus()
                delay(30_000L)
            }
        }
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (DeviceOwnerStatusRefresh.shouldRefresh(event)) refreshStatus()
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
    ) {
        PdCard(title = "Device management") {
            val loading = status.readErrors.contains("status_loading")
            val (managementLabel, managementTone) =
                when (status.readState) {
                    DeviceOwnerStatusReadState.CONFIRMED_OWNER -> "managed" to PdBadgeTone.Ok
                    DeviceOwnerStatusReadState.CONFIRMED_UNMANAGED -> "not managed" to PdBadgeTone.Neutral
                    DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE -> "could not verify" to PdBadgeTone.Warn
                    DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL -> "partly verified" to PdBadgeTone.Warn
                }
            // A read that is still running is not a failure to verify. The card used to wear
            // a warning badge and say "could not verify" from the first frame, which told a
            // parent something was wrong before anything had been looked at; the placeholder
            // claims only that the reading is happening, and says so once rather than as a
            // row of bars (CalmSkeleton clears itself from the tree).
            if (loading) {
                CalmSkeleton(
                    modifier = Modifier.fillMaxWidth(),
                    lines = 3,
                    label = "Reading the phone's management state",
                )
            } else {
                PdStatusBadge(label = managementLabel, tone = managementTone)
                Text(
                    when (status.readState) {
                        DeviceOwnerStatusReadState.CONFIRMED_OWNER ->
                            "This phone is managed by Phone Diary. The controls below are visible to you and are recorded in the phone's receipt."
                        DeviceOwnerStatusReadState.CONFIRMED_UNMANAGED ->
                            "This phone is not managed by Phone Diary. No Device Owner controls are active."
                        DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE ->
                            "Phone management could not be verified because the Android Device Policy service is unavailable."
                        DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL ->
                            "Phone management is present, but some Android policy state could not be verified. Controls remain closed until the state can be read completely."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (status.isConfirmedOwner) {
                OwnerStatusDetails(status)
            } else if (status.readState == DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL) {
                Text(
                    "Unavailable checks: ${unavailableChecksLabel(status.readErrors)}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        // The unenrolment question only exists on a phone that is managed, and it is answered
        // by the portal rather than here — the card says so where a person would look for it.
        if (status.isConfirmedOwner) {
            GuardedUnenrollCard()
        }
    }
}
