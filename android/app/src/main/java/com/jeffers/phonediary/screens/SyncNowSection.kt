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

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PdPrimaryButton(
            label = if (running) "Checking in…" else "Check in now",
            enabled = !running,
            // The spinner and the verb say the same thing twice on purpose: one is read at a
            // glance, the other is heard, and a disabled button with no reason is a dead end.
            loading = running,
            onClick = {
                running = true
                receipt = ""
                scope.launch {
                    // runNow goes through the sync gate, so a tap during a background pass
                    // waits for that one to finish instead of uploading beside it.
                    val outcome =
                        withContext(Dispatchers.IO) {
                            runCatching { SyncWorker.runNow(context) }.getOrNull()
                        }
                    // Re-read what the pass wrote, rather than assuming the answer: the
                    // refusal is recorded in the enrollment, and the screen above this
                    // button reads the same record.
                    val enrollment =
                        withContext(Dispatchers.IO) { DeviceStore(context).load() }
                    receipt =
                        ManualSyncResult
                            .of(
                                // Compared by value: Result's subclasses are library-restricted
                                // and cannot be named from app code, while success()/failure()/
                                // retry() define value equality for exactly this comparison.
                                completed = outcome == ListenableWorker.Result.success(),
                                problem = enrollment?.syncProblem.orEmpty(),
                            ).sentence()
                    running = false
                    if (enrollment != null) onEnrollmentChanged(enrollment)
                }
            },
        )
        Text(
            "Sends what this phone has recorded right now, instead of waiting for the next " +
                "automatic check-in.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (receipt.isNotBlank()) {
            Text(receipt, style = MaterialTheme.typography.bodySmall)
        }
    }
}
