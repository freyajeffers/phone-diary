package com.jeffers.phonediary.guard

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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.UsageCollector
import com.jeffers.phonediary.guard.Allowance
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.UsageLedger
import com.jeffers.phonediary.ui.LimitRow
import com.jeffers.phonediary.ui.LimitsSummary
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdEmptyState
import com.jeffers.phonediary.ui.PdLimitProgressRow
import com.jeffers.phonediary.ui.R
import kotlinx.coroutines.delay

/** How often the numbers on screen are recomputed while it is open. */
private const val REFRESH_MILLIS = 30_000L

/**
 * "Your limits" — the child's view of the budgets the guard enforces, and the second of the
 * child home's six cards.
 *
 * Reads `PolicyStore` (the verified policy, not a copy) and `UsageLedger` (the same
 * counter the guard measures against), so what the screen says is what the phone does.
 * Recomputes every thirty seconds: a child watching the screen to see how much is left
 * should not have to close and reopen it to find out.
 *
 * Every colour here is a Material role, never a literal: the section has no idea whether
 * it is being drawn on warm paper or warm charcoal, and the theme's contrast tests are
 * the only place that decision is checked. The copy lives in `strings.xml` so the
 * sentence a child reads has one home rather than being scattered through this file.
 *
 * Each row is a sentence, a badge and a bar. The sentence reports the remaining time, the
 * bar shows the consumed fraction, and the badge names the state; together they remain useful
 * to colour-blind readers, screen readers and black-and-white screenshots. None is decoration
 * for the others, and none is drawn here: the row is `PdLimitProgressRow` from the component
 * kit, so the bar and the badge a child reads on this screen are the same ones the next
 * screen gets, and the urgency is decided once in [LimitsSummary].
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

    // Through Compose's resource API rather than `context.getString`, so a locale or
    // configuration change is observed instead of leaving a stale sentence on screen
    // (Compose lint's LocalContextGetResourceValueCall). The removed-app label is also a
    // key of the block below: it is part of what a row's text is built from.
    val title = stringResource(R.string.limits_title)
    val noneToday = stringResource(R.string.limits_none_today)
    val setByParent = stringResource(R.string.limits_set_by_parent)
    val removedAppLabel = stringResource(R.string.limits_app_removed)

    val store = remember(refresh) { PolicyStore(context) }
    val hasPolicy = remember(refresh) { store.load() != null }
    // No policy is not "no limits": it is "not set up yet", and the status sentence
    // above the section already says so. An empty list here would read as permission.
    if (!hasPolicy) return

    val rows =
        remember(refresh, removedAppLabel) {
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
                    runCatching {
                        packages.getApplicationLabel(packages.getApplicationInfo(pkg, 0)).toString()
                    }.getOrElse { removedAppLabel }
                },
                // A granted request raises the budget through Allowance; the note under
                // the bar says where the extra time came from, because a bar that grew by
                // itself overnight is a mystery to the child it applies to.
                bonusSeconds = { pkg -> bonuses.bonusToday(pkg) * 60 },
            )
        }

    // One of the child home's six cards, and the one that answers "how much time do I have?".
    // The title is the card's heading — a landmark a screen reader can jump between — rather
    // than a paragraph that happens to be set larger.
    PdCard(modifier = modifier, title = title) {
        if (rows.isEmpty()) {
            PdEmptyState(
                illustration = R.drawable.ill_pd_quiet_day,
                title = noneToday,
            )
        } else {
            rows.forEach { row ->
                PdLimitProgressRow(
                    sentence = stringResource(R.string.limits_row, row.label, LimitsSummary.sentence(row)),
                    fraction = row.usedFraction,
                    announced = if (row.isInstalled) LimitsSummary.progress(row) else null,
                    contentDescription =
                        if (row.isInstalled) {
                            val usedMinutes = LimitsSummary.minutes(row.usedSeconds.coerceAtLeast(0))
                            val budgetMinutes = LimitsSummary.minutes(row.budgetSeconds.coerceAtLeast(0))
                            val usedLabel =
                                pluralStringResource(
                                    R.plurals.notification_minutes,
                                    usedMinutes,
                                    usedMinutes,
                                )
                            val budgetLabel =
                                pluralStringResource(
                                    R.plurals.notification_minutes,
                                    budgetMinutes,
                                    budgetMinutes,
                                )
                            stringResource(
                                R.string.limits_progress_description,
                                usedLabel,
                                budgetLabel,
                            )
                        } else {
                            null
                        },
                    note = bonusNote(row),
                    urgency = LimitsSummary.urgency(row),
                )
            }
        }

        Text(
            // Not "and applied by this phone": with the accessibility service off, nothing is
            // applied, and the guard card below says so in its own tone.
            setByParent,
            style = MaterialTheme.typography.bodySmall,
            // The quiet tone is the theme's, and the theme test holds it above 4.5:1 on
            // every surface this section can be drawn on.
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The line under a bar that says where extra time came from.
 *
 * Null when nothing was granted today, and null when the app has been removed: a removed
 * app's rule survives in the policy, but there is no remaining time to explain a grant
 * against. A grant is carried in seconds and displayed in minutes, which is the unit the
 * sentence above the bar counts in.
 */
@Composable
private fun bonusNote(row: LimitRow): String? {
    if (!row.isInstalled || row.bonusSeconds <= 0) return null
    return stringResource(R.string.limits_bonus_added, LimitsSummary.minutes(row.bonusSeconds))
}
