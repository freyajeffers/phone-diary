package com.jeffers.phonediary.guard

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * The block screen.
 *
 * Deliberately not punitive and not mysterious: it names the app, says how much
 * time was allowed, and offers exactly one action. A child who understands why
 * an app closed is being told the truth; a child who sees a silent crash is
 * being lied to, and will learn to work around it.
 *
 * The limits shown come from the verified policy on this device, so what the
 * screen claims is what the device actually enforced.
 */
class BlockActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val packageName = intent.getStringExtra(EXTRA_PACKAGE) ?: ""
        val budget = intent.getIntExtra(EXTRA_BUDGET_SECONDS, 0)
        val used = intent.getIntExtra(EXTRA_USED_SECONDS, 0)
        val appLabel = labelFor(packageName)

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BlockScreen(
                        appLabel = appLabel,
                        budgetMinutes = budget / 60,
                        usedMinutes = used / 60,
                        onClose = ::goHome,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The service uses this to tell "our screen is up" from "the app is up".
        BlockState.showing = true
    }

    override fun onPause() {
        super.onPause()
        BlockState.showing = false
    }

    override fun onDestroy() {
        super.onDestroy()
        BlockState.showing = false
    }

    private fun labelFor(packageName: String): String = runCatching {
        val info = packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)

    private fun goHome() {
        val home = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(home)
        finishAndRemoveTask()
    }

    companion object {
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_BUDGET_SECONDS = "budget_seconds"
        const val EXTRA_USED_SECONDS = "used_seconds"
    }
}

@Composable
private fun BlockScreen(
    appLabel: String,
    budgetMinutes: Int,
    usedMinutes: Int,
    onClose: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Time's up for $appLabel",
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )

        Text(
            text = if (budgetMinutes > 0) {
                "The limit for today was $budgetMinutes minutes, and you have used $usedMinutes."
            } else {
                "This app is not available today."
            },
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 16.dp),
        )

        Text(
            text = "A parent can change this in the family portal. Emergency calls always work.",
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 24.dp),
        )

        Button(
            onClick = onClose,
            modifier = Modifier.padding(top = 32.dp),
        ) {
            Text("Close")
        }
    }
}
