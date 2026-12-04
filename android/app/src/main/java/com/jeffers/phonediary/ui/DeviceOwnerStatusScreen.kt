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
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jeffers.phonediary.admin.DeviceOwnerFeatureGate
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerStatusReader
import com.jeffers.phonediary.admin.DeviceOwnerStatusRefresh
import com.jeffers.phonediary.admin.DeviceOwnerUnenroller
import com.jeffers.phonediary.update.UpdateStatusOutcome
import com.jeffers.phonediary.update.UpdateStatusState
import kotlinx.coroutines.Dispatchers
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

@Composable
fun DeviceOwnerStatusScreen(
    modifier: Modifier = Modifier,
    onUnenrolled: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(DeviceOwnerStatusReader.read(context)) }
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

    LaunchedEffect(context) { refreshStatus() }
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
            if (status.isOwner) {
                "This phone is managed by Phone Diary. The controls below are visible to you and are recorded in the phone's receipt."
            } else {
                "This phone is not managed by Phone Diary. No Device Owner controls are active."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        if (status.isOwner) {
            Text(
                "Lifecycle safety gate: ${
                    if (status.phase1Verified) "verified" else "waiting for physical Phase 1 verification"
                }",
            )
            Text(
                "Managed replacement evidence: ${
                    if (status.phase1Evidence) "recorded" else "not recorded"
                }",
            )
            Text("Active restrictions: ${status.restrictions.joinToString().ifBlank { "none" }}")
            Text("Phone Diary uninstall blocked: ${status.uninstallBlocked}")
            Text("Phone Diary force-stop/data controls blocked: ${status.userControlDisabled}")
            Text("Suspended apps: ${status.suspendedPackages.joinToString().ifBlank { "none" }}")
            Text("Hidden apps: ${status.hiddenPackages.joinToString().ifBlank { "none" }}")
            Text("Focus allowlist: ${status.lockTaskPackages.joinToString().ifBlank { "not active" }}")
            Text("Private DNS: ${status.privateDns.ifBlank { "automatic" }}")
            Text("Always-on VPN: ${status.vpn.ifBlank { "off" }}")
            Text("Factory reset protection accounts: ${status.frpAccounts} configured")
            Text("Hardening profile: ${status.hardeningProfile?.name?.lowercase() ?: "unknown"}")
            Text(
                "Affiliation: ${
                    if (status.affiliationVerified) "verified" else "not verified"
                }",
            )
            Text("Last update check: ${formatUpdateStatus(status.updateStatus)}")

            OutlinedTextField(
                value = pin,
                onValueChange = { pin = it.filter(Char::isDigit).take(12) },
                label = { Text("Parent PIN") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    runCatching { DeviceOwnerUnenroller.configurePin(context, pin) }
                        .onSuccess {
                            message = "Offboarding PIN saved on this phone."
                            refreshStatus()
                        }.onFailure { message = it.message ?: "Could not save the PIN." }
                },
                enabled = DeviceOwnerGuard.isOwner(context) && pin.length in 4..12,
            ) { Text("Save or change offboarding PIN") }
            Button(
                onClick = { confirming = true },
                enabled = DeviceOwnerUnenroller.hasConfiguredPin(context) && pin.length in 4..12,
            ) { Text("Remove Device Owner management") }

            if (!status.phase1Verified) {
                OutlinedTextField(
                    value = gatePhrase,
                    onValueChange = { gatePhrase = it.take(15) },
                    label = { Text("Type PHASE1-VERIFIED after managed replacement evidence is recorded") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    onClick = {
                        runCatching {
                            check(gatePhrase == "PHASE1-VERIFIED") { "type the exact confirmation phrase" }
                            DeviceOwnerFeatureGate.markPhase1Verified(context)
                            message = "Phase 2-4 controls are now eligible for the signed policy."
                            refreshStatus()
                        }.onFailure { message = it.message ?: "The lifecycle gate remains closed." }
                    },
                    enabled = status.phase1Evidence && status.isOwner,
                ) { Text("Open managed-control gate") }
            }
        }
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
    }

    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Remove device management?") },
            text = {
                Text(
                    "Phone Diary will clear restrictions, restore apps, and clear DNS, VPN, and " +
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
