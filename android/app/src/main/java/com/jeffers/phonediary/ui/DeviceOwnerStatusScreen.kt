package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.admin.DeviceOwnerFeatureGate
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.admin.DeviceOwnerStatusReader
import com.jeffers.phonediary.admin.DeviceOwnerStatusRefresh
import com.jeffers.phonediary.admin.DeviceOwnerUnenroller
import com.jeffers.phonediary.update.UpdateStatusOutcome
import com.jeffers.phonediary.update.UpdateStatusState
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
private fun OwnerStatusDetails(status: DeviceOwnerStatus) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Local lifecycle gate: ${
                if (status.phase1Verified) "open after local updater/PIN evidence" else "closed"
            }",
        )
        Text(
            "Managed replacement evidence: ${
                if (status.phase1Evidence) "recorded" else "not recorded"
            }. Physical Device Owner acceptance is a separate release check.",
        )
        Text(
            "Active restrictions: ${
                verifiedList(status, setOf("restrictions"), status.restrictions, "none")
            }",
        )
        Text(
            "Phone Diary uninstall blocked: ${
                verifiedBoolean(status, setOf("uninstall_block"), status.uninstallBlocked)
            }",
        )
        Text(
            "Phone Diary force-stop/data controls blocked: ${
                verifiedBoolean(status, setOf("user_control"), status.userControlDisabled)
            }",
        )
        Text(
            "Suspended apps: ${
                verifiedList(
                    status,
                    setOf("package_inventory", "suspended"),
                    status.suspendedPackages,
                    "none",
                )
            }",
        )
        Text(
            "Hidden apps: ${
                verifiedList(status, setOf("package_inventory", "hidden"), status.hiddenPackages, "none")
            }",
        )
        Text(
            "Focus allowlist: ${
                verifiedList(status, setOf("lock_task"), status.lockTaskPackages, "not active")
            }",
        )
        Text(
            "Private DNS: ${
                verifiedText(status, setOf("private_dns"), status.privateDns, "automatic")
            }",
        )
        Text(
            "Always-on VPN: ${
                verifiedText(status, setOf("vpn"), status.vpn, "off")
            }",
        )
        Text(
            "Factory reset protection accounts: ${
                if (fieldUnavailable(status, setOf("frp"))) "could not verify" else status.frpAccounts
            } configured",
        )
        Text(
            "Hardening profile: ${
                if (fieldUnavailable(status, setOf("policy"))) {
                    "could not verify"
                } else {
                    status.hardeningProfile?.name?.lowercase() ?: "unknown"
                }
            }",
        )
        Text(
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
        Text("Last update check: ${formatUpdateStatus(status.updateStatus)}")
    }
}

@Composable
private fun OwnerLifecycleControls(
    context: android.content.Context,
    status: DeviceOwnerStatus,
    pin: String,
    onPinChange: (String) -> Unit,
    gatePhrase: String,
    onGatePhraseChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onMessage: (String) -> Unit,
    onRequestRemoval: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = pin,
            onValueChange = { onPinChange(it.filter(Char::isDigit).take(12)) },
            label = { Text("Parent PIN") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                runCatching { DeviceOwnerUnenroller.configurePin(context, pin) }
                    .onSuccess {
                        onMessage("Offboarding PIN saved on this phone.")
                        onRefresh()
                    }.onFailure { onMessage(it.message ?: "Could not save the PIN.") }
            },
            enabled = DeviceOwnerGuard.isOwner(context) && pin.length in 4..12,
        ) { Text("Save or change offboarding PIN") }
        Button(
            onClick = onRequestRemoval,
            enabled = DeviceOwnerUnenroller.hasConfiguredPin(context) && pin.length in 4..12,
        ) { Text("Remove Device Owner management") }

        if (!status.phase1Verified) {
            OutlinedTextField(
                value = gatePhrase,
                onValueChange = { onGatePhraseChange(it.take(15)) },
                label = { Text("Type LOCAL-PHASE1-ACK after updater and PIN evidence is recorded") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            TextButton(
                onClick = {
                    runCatching {
                        check(gatePhrase == "LOCAL-PHASE1-ACK") {
                            "type the exact local acknowledgement phrase"
                        }
                        DeviceOwnerFeatureGate.markPhase1Verified(context)
                        onMessage(
                            "Local Phase 1 evidence acknowledged; physical Device Owner " +
                                "acceptance remains a release check.",
                        )
                        onRefresh()
                    }.onFailure { onMessage(it.message ?: "The lifecycle gate remains closed.") }
                },
                enabled = status.phase1Evidence && status.isConfirmedOwner,
            ) { Text("Acknowledge local lifecycle evidence") }
        }
    }
}

@Composable
fun DeviceOwnerStatusScreen(
    modifier: Modifier = Modifier,
    onUnenrolled: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(DeviceOwnerStatus.loading()) }
    var pin by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var confirming by remember { mutableStateOf(false) }
    var gatePhrase by remember { mutableStateOf("") }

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
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Device management", style = MaterialTheme.typography.titleMedium)
        Text(
            when (status.readState) {
                DeviceOwnerStatusReadState.CONFIRMED_OWNER ->
                    "This phone is managed by Phone Diary. The controls below are visible to you and are recorded in the phone's receipt."
                DeviceOwnerStatusReadState.CONFIRMED_UNMANAGED ->
                    "This phone is not managed by Phone Diary. No Device Owner controls are active."
                DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE ->
                    if (status.readErrors.contains("status_loading")) {
                        "Reading phone management state…"
                    } else {
                        "Phone management could not be verified because the Android Device Policy service is unavailable."
                    }
                DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL ->
                    "Phone management is present, but some Android policy state could not be verified. Controls remain closed until the state can be read completely."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        if (status.isConfirmedOwner) {
            OwnerStatusDetails(status)
            OwnerLifecycleControls(
                context = context,
                status = status,
                pin = pin,
                onPinChange = { pin = it },
                gatePhrase = gatePhrase,
                onGatePhraseChange = { gatePhrase = it },
                onRefresh = { refreshStatus() },
                onMessage = { message = it },
                onRequestRemoval = { confirming = true },
            )
        } else if (status.readState == DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL) {
            Text(
                "Unavailable checks: ${status.readErrors.joinToString().ifBlank { "unknown" }}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
    }

    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Remove device management?") },
            text = {
                Text(
                    "Phone Diary will restore captured restrictions, package state, apps, DNS, VPN, and " +
                        "factory-reset protection before removing Device Owner. " +
                        "The diary stays on the phone.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    val report = DeviceOwnerUnenroller.unenroll(context, pin)
                    message =
                        if (report.ownerCleared) {
                            "Device management removed. You can uninstall Phone Diary now."
                        } else {
                            "Management was not removed: " +
                                report.errors.joinToString().ifBlank { "check the PIN and device state" }
                        }
                    if (report.ownerCleared) {
                        refreshStatus()
                        onUnenrolled()
                    }
                }) { Text("Confirm removal") }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Keep management") } },
        )
    }
}
