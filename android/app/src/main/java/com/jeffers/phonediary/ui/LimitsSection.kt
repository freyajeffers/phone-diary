package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.UsageCollector
import com.jeffers.phonediary.guard.Allowance
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.UsageLedger
import kotlinx.coroutines.delay

/** How often the numbers on screen are recomputed while it is open. */
private const val REFRESH_MILLIS = 30_000L

/**
 * "Your limits" — the child's view of the budgets the guard enforces.
 *
 * Reads `PolicyStore` (the verified policy, not a copy) and `UsageLedger` (the same
 * counter the guard measures against), so what the screen says is what the phone does.
 * Recomputes every thirty seconds: a child watching the screen to see how much is left
 * should not have to close and reopen it to find out.
 */
@Composable
fun LimitsSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(REFRESH_MILLIS)
            refresh++
        }
    }

    val store = remember(refresh) { PolicyStore(context) }
    val hasPolicy = remember(refresh) { store.load() != null }
    // No policy is not "no limits": it is "not set up yet", and the status sentence
    // above the section already says so. An empty list here would read as permission.
    if (!hasPolicy) return

    val rows =
        remember(refresh) {
            val ledger = UsageLedger(context)
            val packages = context.packageManager
            val rules = store.rules()
            val bonuses = BonusStore(context)
            // The guard seeds its ledger from the platform's counters; this screen did not,
            // so a freshly armed guard blocked at once while the child read "0 used". Same
            // source here, so the two cannot disagree.
            val platformToday =
                UsageCollector(context).todayBuckets().associate { it.packageName to it.foregroundSeconds }
            LimitsSummary.rows(
                rules = rules,
                usedSeconds = { pkg -> maxOf(ledger.secondsToday(pkg), platformToday[pkg] ?: 0) },
                budgetSeconds = { pkg ->
                    Allowance.effectiveBudgetSeconds(
                        limitSeconds = rules[pkg] ?: 0,
                        bonusMinutes = bonuses.bonusToday(pkg),
                        floorSeconds = bonuses.floorToday(pkg),
                    )
                },
                installed = { pkg -> runCatching { packages.getApplicationInfo(pkg, 0) }.isSuccess },
                label = { pkg ->
                    // A rule outlives the app it was set for, and "com.example.chat" is not
                    // a name a child can use. Say what happened instead of printing the id.
                    runCatching {
                        packages.getApplicationLabel(packages.getApplicationInfo(pkg, 0)).toString()
                    }.getOrElse { "An app that is no longer on this phone" }
                },
            )
        }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Your limits", style = MaterialTheme.typography.titleMedium)

        if (rows.isEmpty()) {
            Text(
                "No app has a daily limit today.",
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            rows.forEach { row ->
                Text(
                    "${row.label} — ${LimitsSummary.sentence(row)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Text(
            // Not "and applied by this phone": with the accessibility service off, nothing is
            // applied, and that banner sits three lines below saying so.
            "Set by your parent.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
