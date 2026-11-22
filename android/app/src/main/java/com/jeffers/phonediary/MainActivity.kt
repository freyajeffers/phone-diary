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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.data.PairingCode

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
    "Optional, off by default: approximate location, and notification text.",
)

@Composable
fun OnboardingScreen() {
    var consented by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }

    val sendable = PairingCode.toSendable(code)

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
            "You can see everything that is recorded, and the app cannot record audio, " +
                "read messages, or capture the screen.",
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
                if (code.isNotEmpty() && sendable == null) {
                    Text("That code is not complete yet (8 characters).")
                } else if (sendable != null) {
                    Text("Will pair with ${PairingCode.format(sendable)}")
                }
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                imeAction = ImeAction.Done,
            ),
            modifier = Modifier.fillMaxWidth(),
        )

        Button(
            onClick = { message = "Pairing needs the API client, which is the next slice." },
            enabled = consented && sendable != null,
        ) { Text("Pair this phone") }

        message?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall)
        }

        Text(
            "Nothing is uploaded until you pair, and nothing is recorded before you agree.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
