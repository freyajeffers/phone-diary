package com.jeffers.phonediary.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.work.ListenableWorker
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.sync.ManualSyncResult
import com.jeffers.phonediary.sync.SyncWorker
import com.jeffers.phonediary.ui.PdLiveStatusText
import com.jeffers.phonediary.ui.PdPrimaryButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Check in now" — the phone owner's own way to send a pass without waiting.
 *
 * Until this existed, every sync was something that happened *to* the phone: a resume, a
 * periodic window, a push wake, or a parent's request from the portal. A child who had just
 * done something they expected their family to see had no way to say "send it", and no way
 * to tell a stalled phone from a quiet one. This is that action, and it runs inline rather
 * than through `SyncScheduler.syncNow`: WorkManager is a request, not a promise, and a "now"
 * that waits for a fifteen-minute window is the button lying.
 *
 * The pass itself is unchanged — same envelope, same gate, same refusals — so this changes
 * *when* a check-in happens, never *what* it contains.
 *
 * A check-in that did not happen is a blocking failure, so it is a dialog rather than a line
 * under the button (docs/18-error-surfacing.md): one sentence (the receipt's own), one action
 * (Retry when the pass is retryable, OK when only re-pairing fixes it). The receipt line stays
 * behind it, so the sentence is still on the screen after the dialog is dismissed.
 */
@Composable
fun SyncNowSection(
    onEnrollmentChanged: (Enrollment) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var receipt by remember { mutableStateOf("") }
    // A plain `remember`, deliberately: the dialog belongs to this composition, so a rotation
    // or a return from the background drops it rather than re-showing it over a screen it no
    // longer describes (the rule `DialogLifecycleContractTest` holds the other dialogs to).
    var refused by remember { mutableStateOf<ManualSyncResult?>(null) }

    fun checkIn() {
        running = true
        receipt = ""
        scope.launch {
            val result = runCheckIn(context)
            receipt = result.sentence()
            // CHECKED_IN is the only answer that is not a failure; the other two are exactly
            // the blocking case.
            refused = result.takeUnless { it == ManualSyncResult.CHECKED_IN }
            running = false
            withContext(Dispatchers.IO) { DeviceStore(context).load() }?.let(onEnrollmentChanged)
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PdPrimaryButton(
            label = if (running) "Checking in…" else "Check in now",
            enabled = !running,
            // The spinner and the verb say the same thing twice on purpose: one is read at a
            // glance, the other is heard, and a disabled button with no reason is a dead end.
            loading = running,
            onClick = { checkIn() },
        )
        Text(
            "Sends what this phone has recorded right now, instead of waiting for the next " +
                "automatic check-in.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (receipt.isNotBlank()) {
            PdLiveStatusText(text = receipt, style = MaterialTheme.typography.bodySmall)
        }
    }
    // Outside the Column: a dialog is a window, not a node in the page.
    val refusal = refused
    if (refusal != null) {
        val retryable = refusal == ManualSyncResult.TRY_AGAIN
        PdErrorDialog(
            sentence = refusal.sentence(),
            actionLabel = if (retryable) "Retry" else "OK",
            onAction =
                if (retryable) {
                    {
                        refused = null
                        checkIn()
                    }
                } else {
                    null
                },
            onDismiss = { refused = null },
        )
    }
}

/**
 * One check-in pass, with its answer read back from what the pass wrote.
 *
 * The refusal is recorded in the enrollment rather than returned, so the record is re-read
 * instead of assumed: "it finished" is not "it worked" ([ManualSyncResult.of]).
 */
private suspend fun runCheckIn(context: android.content.Context): ManualSyncResult {
    // runNow goes through the sync gate, so a tap during a background pass waits for that
    // one to finish instead of uploading beside it.
    val outcome =
        withContext(Dispatchers.IO) {
            runCatching { SyncWorker.runNow(context) }.getOrNull()
        }
    val enrollment = withContext(Dispatchers.IO) { DeviceStore(context).load() }
    return ManualSyncResult.of(
        // Compared by value: Result's subclasses are library-restricted and cannot be named
        // from app code, while success()/failure()/retry() define value equality for exactly
        // this comparison.
        completed = outcome == ListenableWorker.Result.success(),
        problem = enrollment?.syncProblem.orEmpty(),
    )
}
