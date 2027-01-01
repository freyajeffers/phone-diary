package com.jeffers.phonediary.guard

import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdDurationChipGroup
import com.jeffers.phonediary.ui.PdLimitProgressRow
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdReasonChipGroup
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PhoneDiaryRadii
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.R
import com.jeffers.phonediary.ui.SectionHeading
import com.jeffers.phonediary.ui.pdBadgeColors
import com.jeffers.phonediary.ui.pdLiveRegion

// The block screen's drawing. It lives beside the activity rather than inside it because
// Detekt allows eleven functions per file and the activity already owns its lifecycle; the
// composables are also the half of this screen that a device test cannot reach, so keeping
// them in one readable file is what makes the source-read contract test meaningful.

/**
 * The screen itself: one state bundle in, one actions bundle out.
 *
 * Kept within the v7 plan's four-parameter ceiling: the guard's facts and the ask's progress
 * travel as named bundles ([BlockScreenState] and, inside it, [BlockRequestUiState]), and the
 * screen's interactions travel in [BlockScreenActions], so a call site cannot silently swap
 * positional arguments.
 *
 * The column scrolls. Chips wrap at 200% font scale, and a Close button pushed off the bottom
 * of a blocking screen is a child trapped in an app that will not close.
 */
@Composable
fun BlockScreen(
    state: BlockScreenState,
    actions: BlockScreenActions,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PhoneDiarySpacing.Xl, vertical = PhoneDiarySpacing.Xl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BlockSummaryCard(state = state)

        if (state.canAsk) {
            if (state.request.showsReasonSelector) {
                Text(
                    text = stringResource(R.string.block_duration_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(top = PhoneDiarySpacing.Xl, bottom = PhoneDiarySpacing.Sm),
                )

                PdDurationChipGroup(
                    options = BLOCK_REQUEST_DURATION_PRESETS,
                    selected = state.request.selectedMinutes,
                    enabled = state.request.canSubmit,
                    onSelect = actions.onSelectMinutes,
                )

                Text(
                    text = stringResource(R.string.block_reason_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(top = PhoneDiarySpacing.Lg, bottom = PhoneDiarySpacing.Sm),
                )

                // The chips wrap and carry the floor in the component kit, so this screen
                // cannot get either wrong. They disappear once a request is on its way: a
                // reason that cannot change the thing it is attached to is a control that
                // lies, and the previous screen let it move while the family had the ask.
                PdReasonChipGroup(
                    reasons = BlockRequestReasons.presets,
                    selected = state.request.selectedReason,
                    enabled = state.request.canSubmit,
                    onSelect = actions.onSelectReason,
                )
            }

            // The sole filled action on the screen: asking a parent is the point, and Close
            // stays outlined so a child can tell which one the app is offering.
            PdPrimaryButton(
                label = state.request.primaryButtonLabel,
                modifier = Modifier.fillMaxWidth().padding(top = PhoneDiarySpacing.Xl),
                enabled = state.request.canSubmit,
                loading = state.request.status is AskStatus.Sending,
                onClick = actions.onAsk,
            )

            if (state.request.status !is AskStatus.Idle) {
                AskStatusBanner(status = state.request.status)
            }

            if (state.request.status is AskStatus.Sent) {
                PdSecondaryButton(
                    label = if (state.request.isCheckingApproval) "Checking…" else "Check now",
                    modifier = Modifier.fillMaxWidth().padding(top = PhoneDiarySpacing.Md),
                    enabled = !state.request.isCheckingApproval,
                    onClick = actions.onCheckApproval,
                )
            }
        }

        PdSecondaryButton(
            label = "Close",
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(top = if (state.canAsk) PhoneDiarySpacing.Md else PhoneDiarySpacing.Xl),
            onClick = actions.onClose,
        )
    }
}

/**
 * Why this app closed, as one sheet of paper: the cause, the numbers, the window and the
 * promise that calls still work.
 *
 * The cause badge is drawn before the headline because the headline is a sentence and the
 * badge is the category: a reader scanning the screen sees "Bedtime" and a moon before they
 * read the words, which is the same three-channel vocabulary the badges use everywhere else
 * (shape, glyph, word) so the reason survives a greyscale screenshot.
 */
@Composable
private fun BlockSummaryCard(state: BlockScreenState) {
    val windowEnd = state.windowEndText()
    PdCard(modifier = Modifier.fillMaxWidth()) {
        // The badge is the category and the headline is the sentence; both are centred so
        // the card reads as one column of facts rather than a left-aligned form.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            CauseBadge(cause = state.cause)
        }

        SectionHeading(
            text = headlineFor(state),
            style = MaterialTheme.typography.headlineSmall,
            modifier =
                Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(top = PhoneDiarySpacing.Sm),
        )

        // Only a daily limit has a fraction to draw. A pause or a bedtime has no budget at
        // all, and an always-blocked app would show 0/0 — a bar that measures nothing is a
        // worse lie than no bar.
        if (state.cause == BlockCause.DAILY_LIMIT && state.budgetSeconds > 0) {
            PdLimitProgressRow(
                sentence = "Used: ${minutesText(state.usedMinutes)}",
                fraction = state.progressFraction,
                announced =
                    ProgressBarRangeInfo(
                        current = state.usedMinutes.toFloat(),
                        range = 0f..state.budgetMinutes.coerceAtLeast(1).toFloat(),
                    ),
                note = "Limit: ${minutesText(state.budgetMinutes)}",
            )
        }

        if (windowEnd != null) {
            val pill =
                if (state.cause == BlockCause.BEDTIME_DOWNTIME) {
                    "Quiet hours until $windowEnd"
                } else {
                    "Paused until $windowEnd"
                }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(PhoneDiaryRadii.Pill),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ) {
                    Text(
                        text = pill,
                        style = MaterialTheme.typography.labelLarge,
                        modifier =
                            Modifier.padding(horizontal = PhoneDiarySpacing.Md, vertical = PhoneDiarySpacing.Xs),
                    )
                }
            }
        }

        Text(
            text = bodyCopyFor(state, windowEnd),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        Text(
            text = footerCopyFor(state.cause),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** The cause as a pill: a glyph and a word, so it never depends on colour alone. */
@Composable
private fun CauseBadge(cause: BlockCause) {
    Surface(
        shape = RoundedCornerShape(PhoneDiaryRadii.Pill),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier.padding(horizontal = PhoneDiarySpacing.Md, vertical = PhoneDiarySpacing.Xs),
        ) {
            Icon(
                painter = painterResource(causeIcon(cause)),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(PhoneDiarySpacing.Xs))
            Text(
                text = cause.badgeLabel,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

/**
 * The ask's answer, in one band that is also one spoken sentence.
 *
 * A failure is the one state announced assertively: the button the child pressed did not do
 * what it looked like it did, and waiting for a pause in speech could mean never hearing it.
 * Progress and answers are polite, because they are what the child is already waiting for.
 * The whole band is one accessibility node and carries its prefix, so TalkBack says
 * "Offline: …" rather than reading an unlabelled icon beside a sentence.
 */
@Composable
private fun AskStatusBanner(status: AskStatus) {
    val tone = toneFor(status)
    val colors = pdBadgeColors(tone)
    val announcement = "${status.statusPrefix}: ${status.statusMessage}"
    Surface(
        shape = RoundedCornerShape(PhoneDiaryRadii.Lg),
        color = colors.container,
        contentColor = colors.content,
        border = BorderStroke(PhoneDiarySpacing.Hairline, colors.border),
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = PhoneDiarySpacing.Md)
                .semantics(mergeDescendants = true) {
                    liveRegion = pdLiveRegion(tone)
                    contentDescription = announcement
                },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = PhoneDiarySpacing.Lg, vertical = PhoneDiarySpacing.Md),
        ) {
            if (status is AskStatus.Sending) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    color = colors.content,
                    modifier = Modifier.size(16.dp).clearAndSetSemantics {},
                )
            } else {
                Icon(
                    painter = painterResource(statusIcon(status)),
                    contentDescription = null,
                    tint = colors.icon,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(modifier = Modifier.width(PhoneDiarySpacing.Sm))
            Text(
                text = announcement,
                style = MaterialTheme.typography.bodySmall,
                color = colors.content,
            )
        }
    }
}

/** The tone that says the same thing as the status, from the shared badge vocabulary. */
private fun toneFor(status: AskStatus): PdBadgeTone =
    when (status) {
        is AskStatus.OfflineError -> PdBadgeTone.Bad
        is AskStatus.Sent, is AskStatus.Approved -> PdBadgeTone.Ok
        is AskStatus.Sending -> PdBadgeTone.Active
        is AskStatus.Denied, AskStatus.Idle -> PdBadgeTone.Neutral
    }

/** The glyph inside the cause badge. Every one is a word the kit already owns. */
private fun causeIcon(cause: BlockCause): Int =
    when (cause) {
        BlockCause.DAILY_LIMIT -> R.drawable.ic_pd_hourglass
        BlockCause.BEDTIME_DOWNTIME -> R.drawable.ic_pd_moon
        BlockCause.PARENT_PAUSE -> R.drawable.ic_pd_pause
        BlockCause.ALWAYS_BLOCKED -> R.drawable.ic_pd_lock
    }

/** The glyph inside the status band; a spinner replaces the sending one. */
private fun statusIcon(status: AskStatus): Int =
    when (status) {
        is AskStatus.Sent -> R.drawable.ic_pd_clock
        is AskStatus.Approved -> R.drawable.ic_pd_check
        is AskStatus.Denied, is AskStatus.Sending, AskStatus.Idle -> R.drawable.ic_pd_alert
        is AskStatus.OfflineError ->
            if (status.isOffline) R.drawable.ic_pd_alert else R.drawable.ic_pd_cross
    }

/**
 * The app's own name, as the launcher shows it. A package id is not a word a child uses.
 *
 * A file-level function rather than a method because the activity counts toward Detekt's
 * function ceiling and this needs nothing from it beyond the package manager it is handed.
 */
fun appLabelFor(
    packageManager: PackageManager,
    packageName: String,
): String =
    runCatching {
        // ApplicationInfoFlags is API 33 and this app ships to 31: the old int-based call is
        // deprecated but is the only one an Android 12 device understands.
        val info =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(
                    packageName,
                    PackageManager.ApplicationInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(packageName, 0)
            }
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)
