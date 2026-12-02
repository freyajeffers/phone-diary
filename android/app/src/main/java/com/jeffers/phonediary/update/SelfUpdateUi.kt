package com.jeffers.phonediary.update

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "PD_UPDATE"

internal sealed interface SelfUpdateUiState {
    data object Idle : SelfUpdateUiState

    data object Checking : SelfUpdateUiState

    data class Available(
        val release: FdroidRelease,
    ) : SelfUpdateUiState

    data class Installing(
        val release: FdroidRelease,
    ) : SelfUpdateUiState

    data class Failed(
        val message: String,
    ) : SelfUpdateUiState
}

/** Checks once whenever the app enters the foreground and offers a transparent update choice. */
@Composable
internal fun SelfUpdatePrompt(context: Context) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<SelfUpdateUiState>(SelfUpdateUiState.Idle) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!SelfUpdateScheduler.APP_OPEN_CHECK_ENABLED) return@repeatOnLifecycle
            val isOwner =
                com.jeffers.phonediary.admin.DeviceOwnerGuard
                    .isOwner(context.applicationContext)
            val isChecking =
                state is SelfUpdateUiState.Checking || state is SelfUpdateUiState.Installing
            if (!SelfUpdateScheduler.shouldPromptOnAppOpen(isOwner, isChecking)) return@repeatOnLifecycle

            state = SelfUpdateUiState.Checking
            val result =
                withContext(Dispatchers.IO) {
                    runCatching { SelfUpdateInstaller.checkForUpdate(context.applicationContext) }
                }
            state =
                result.fold(
                    onSuccess = { release ->
                        release?.let(SelfUpdateUiState::Available) ?: SelfUpdateUiState.Idle
                    },
                    onFailure = { error ->
                        Log.w(TAG, "app-open update check failed", error)
                        SelfUpdateUiState.Idle
                    },
                )
        }
    }

    when (val current = state) {
        is SelfUpdateUiState.Available ->
            UpdateAvailableDialog(
                context = context,
                release = current.release,
                onDismiss = { state = SelfUpdateUiState.Idle },
                onInstall = {
                    state = SelfUpdateUiState.Installing(current.release)
                    scope.launch {
                        val result =
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    SelfUpdateInstaller.install(
                                        context.applicationContext,
                                        current.release,
                                    )
                                }
                            }
                        state =
                            result.fold(
                                onSuccess = { attempt ->
                                    when (attempt) {
                                        UpdateAttempt.SUBMITTED,
                                        UpdateAttempt.USER_ACTION_REQUIRED,
                                        -> SelfUpdateUiState.Idle
                                        UpdateAttempt.NO_UPDATE ->
                                            SelfUpdateUiState.Failed(
                                                "This update is no longer newer than the installed app.",
                                            )
                                        UpdateAttempt.SKIPPED ->
                                            SelfUpdateUiState.Failed(
                                                "The update could not be started on this phone.",
                                            )
                                    }
                                },
                                onFailure = { error ->
                                    Log.w(TAG, "update installation was not started", error)
                                    SelfUpdateUiState.Failed(
                                        "The update could not be started. The scheduled update will try again.",
                                    )
                                },
                            )
                    }
                },
            )
        is SelfUpdateUiState.Installing ->
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Starting update") },
                text = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator()
                        Text("Verifying and preparing version ${current.release.versionName}…")
                    }
                },
                confirmButton = {},
            )
        is SelfUpdateUiState.Failed ->
            AlertDialog(
                onDismissRequest = { state = SelfUpdateUiState.Idle },
                title = { Text("Update not started") },
                text = { Text(current.message) },
                confirmButton = {
                    TextButton(onClick = { state = SelfUpdateUiState.Idle }) {
                        Text("OK")
                    }
                },
            )
        SelfUpdateUiState.Checking,
        SelfUpdateUiState.Idle,
        -> Unit
    }
}

@Composable
private fun UpdateAvailableDialog(
    context: Context,
    release: FdroidRelease,
    onDismiss: () -> Unit,
    onInstall: () -> Unit,
) {
    val installDescription =
        if (DeviceOwnerGuard.isOwner(context)) {
            "This managed phone can install it without another confirmation."
        } else {
            "Android will show its normal confirmation screen before installing it."
        }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Phone Diary update available") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Version ${release.versionName} is ready to install.")
                Text(installDescription, style = MaterialTheme.typography.bodySmall)
                Text(
                    "The APK will be checked against the signed repository before Android receives it.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            Button(onClick = onInstall) { Text("Update now") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Wait for scheduled update") }
        },
    )
}
