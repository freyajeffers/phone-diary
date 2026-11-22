package com.jeffers.phonediary

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.data.EnrollmentService
import com.jeffers.phonediary.data.PairingCode
import com.jeffers.phonediary.sync.SyncScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.Context

/**
 * Onboarding. Deliberately a single consent screen rather than a permission
 * prompt per request (§19.6): the child sees the whole list once, agrees once,
 * and can revisit it in Settings.
 *
 * Everything on this screen is visible to the child, and it says what is
 * recorded rather than what is "protected".
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Surface { OnboardingScreen() } } }
    }
}

private val DISCLOSURE = listOf(
    "App usage: which apps are in the foreground, and for how long.",
    "Screen on and off, and when the phone is unlocked.",
    "Which apps are installed, opened, added, and removed.",
    "Notification text, and approximate location — only when the parent's policy asks for it.",
    "Screen text: the words visible on screen when the policy asks for it. Never in a " +
        "password field, never from an app your family has blocked, and only a short " +
        "excerpt each time rather than a recording.",
)

private sealed interface PairState {
    data object Idle : PairState
    data object Working : PairState
    data class Done(val familyId: String, val deviceId: String) : PairState
    data class Failed(val message: String) : PairState
}

@Composable
fun OnboardingScreen() {
    var consented by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var state by remember { mutableStateOf<PairState>(PairState.Idle) }
    val scope = rememberCoroutineScope()

    val context = LocalContext.current
    val sendable = PairingCode.toSendable(code)
    val configured = BuildConfig.SUPABASE_ANON_KEY.isNotBlank()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Phone Diary", style = MaterialTheme.typography.headlineSmall)
        Text(
            "This phone keeps a diary of what happens on it, and shares it with a parent.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Text("What is recorded", style = MaterialTheme.typography.titleMedium)
        DISCLOSURE.forEach { line ->
            Row(verticalAlignment = Alignment.Top) {
                Text("•  ", style = MaterialTheme.typography.bodyMedium)
                Text(line, style = MaterialTheme.typography.bodyMedium)
            }
        }

        Text(
            "You can see everything that is recorded. The app cannot record audio or " +
                "video, cannot read passwords, and cannot take screenshots.",
            style = MaterialTheme.typography.bodySmall,
        )

        // The block list is shown here because it is a rule about this phone's
        // owner, not a secret held over them.
        val capturePrefs = context.getSharedPreferences("capture", 0)
        val blocked = capturePrefs.getString("blocked", "").orEmpty()
        val retention = capturePrefs.getString("retention_days", "7").orEmpty()
        Text("What is kept", style = MaterialTheme.typography.titleMedium)
        Text(
            "The diary keeps $retention days of activity.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            if (blocked.isBlank()) {
                "No apps are blocked from recording."
            } else {
                "Not recorded, at your family's request: " + blocked.split(',').joinToString(", ")
            },
            style = MaterialTheme.typography.bodySmall,
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = consented, onCheckedChange = { consented = it })
            Text("I understand what this phone shares.", style = MaterialTheme.typography.bodyMedium)
        }

        OutlinedTextField(
            value = code,
            onValueChange = { code = it.take(12) },
            label = { Text("Pairing code from the parent") },
            singleLine = true,
            isError = code.isNotEmpty() && sendable == null,
            supportingText = {
                when {
                    code.isNotEmpty() && sendable == null ->
                        Text("That code is not complete yet (8 characters).")
                    sendable != null -> Text("Will pair with ${PairingCode.format(sendable)}")
                }
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                imeAction = ImeAction.Done,
            ),
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = {
                    val toSend = sendable ?: return@Button
                    state = PairState.Working
                    scope.launch { state = withContext(Dispatchers.IO) { pairDevice(context, toSend) } }
                },
                enabled = consented && sendable != null && state !is PairState.Working && configured,
            ) { Text("Pair this phone") }

            if (state is PairState.Working) CircularProgressIndicator()
        }

        when (val current = state) {
            is PairState.Done -> Text(
                "Paired. This phone is part of the family now, and the parent can see what it records. " +
                    "Recording starts on the next sync.",
                style = MaterialTheme.typography.bodyMedium,
            )
            is PairState.Failed -> Text(current.message, style = MaterialTheme.typography.bodySmall)
            else -> Unit
        }

        if (!configured) {
            Text(
                "This build has no backend configured, so pairing is disabled.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Spacer(Modifier.height(4.dp))
        Text(
            "Nothing is uploaded until you pair, and nothing is recorded before you agree.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * Enrollment: a fresh anonymous user for this device, a keypair generated on
 * this phone, and one call that binds both to the family whose code was typed.
 * Scheduling starts here rather than at first launch so an unpaired phone never
 * has a worker waking up to do nothing.
 */
private fun pairDevice(context: Context, code: String): PairState =
    EnrollmentService.pair(context, code, "Android phone").fold(
        onSuccess = { enrollment ->
            SyncScheduler.ensurePeriodic(context)
            SyncScheduler.syncNow(context)
            PairState.Done(enrollment.familyId, enrollment.deviceId)
        },
        onFailure = { error -> PairState.Failed(error.message ?: "Pairing failed.") },
    )
