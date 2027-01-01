package com.jeffers.phonediary.screens

// The pieces the Diary audit is drawn from: the intro and its action, the summary, the
// filter strip, one row with its details, and the export. Split from the card that arranges
// them so each file stays a thing a reader can hold, and so the row -- the part with the most
// to say -- is on its own.
//
// Every state is said three ways, never colour alone: a glyph ("✓", "✕", "?", "-"), a word
// ("intact", "broken", "unchecked", "empty") and the container's tone. A reader who cannot
// tell the hues apart still reads the same sentence as everyone else.

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.jeffers.phonediary.data.DiaryAudit
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PdStatusBadge
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.minimumTouchTarget

/**
 * What this is, and the one action that re-runs it.
 *
 * The action is a button rather than an automatic refresh on every recomposition: the page is
 * a claim about the database, and a claim that re-reads itself while someone is reading it is
 * a claim that moves under them. [canVerify] is false while a run is in flight, so a second
 * press cannot start a second read.
 */
@Composable
internal fun AuditIntro(
    running: Boolean,
    canVerify: Boolean,
    onVerify: () -> Unit,
) {
    Text(
        "Every row this phone keeps -- the events waiting to be sent, the ones set aside, " +
            "your receipt, the policy and the notes -- is read here and checked against " +
            "itself. Nothing is compared against a server and nothing leaves the phone.",
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedButton(
        onClick = onVerify,
        modifier = Modifier.minimumTouchTarget(),
        enabled = canVerify,
    ) {
        Text(if (running) "Checking…" else "Verify everything")
    }
}

/** A read that failed, said once and loudly enough that it is not mistaken for an empty diary. */
@Composable
internal fun AuditFailure(sentence: String) {
    Text(
        sentence,
        modifier =
            Modifier
                .fillMaxWidth()
                .semantics { liveRegion = LiveRegionMode.Assertive },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}

/**
 * The summary: the queue's sentence, then the other tables', then the counts as badges.
 *
 * The first line is deliberately the same string the export writes, so a person comparing
 * the screen with a saved file compares two identical sentences rather than two summaries
 * that agree.
 */
@Composable
internal fun AuditSummary(report: DiaryAudit.Report) {
    Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
        Text(report.summary(), style = MaterialTheme.typography.bodyMedium)
        Text(report.otherSummary(), style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm)) {
            PdStatusBadge(
                label = if (report.allIntact) "all checked" else "${report.broken + report.notVerified} to look at",
                tone = if (report.allIntact) PdBadgeTone.Ok else PdBadgeTone.Bad,
            )
            if (report.unchecked > 0) {
                PdStatusBadge(label = "${report.unchecked} cannot check", tone = PdBadgeTone.Neutral)
            }
            PdStatusBadge(label = "${report.signed} signatures verified", tone = PdBadgeTone.Active)
            Text(
                "Every hash on this page is shown in full under its row, and the export keeps " +
                    "them in full: a shortened hash cannot be checked by anyone.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/**
 * The filter strip: one toggle per view, each with how many rows it would show.
 *
 * A `FlowRow` like the tab strip and for the same reason -- eight labels at 200% type on a
 * 320dp phone are a row that clips or a row that wraps, and wrapping keeps every choice.
 * Selected is spoken as well as drawn ([stateDescription]), because a fill alone is a state
 * a colour-blind reader cannot see.
 */
@Composable
internal fun AuditFilters(
    selected: DiaryAudit.Filter,
    counts: (DiaryAudit.Filter) -> Int,
    onSelect: (DiaryAudit.Filter) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
    ) {
        DiaryAudit.Filter.entries.forEach { filter ->
            val isSelected = filter == selected
            FilterToggle(
                label = "${filter.label} (${counts(filter)})",
                selected = isSelected,
                onClick = { onSelect(filter) },
            )
        }
    }
}

@Composable
private fun FilterToggle(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    androidx.compose.material3.FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        modifier =
            Modifier
                .minimumTouchTarget()
                .semantics { stateDescription = if (selected) "Selected" else "Not selected" },
    )
}

/** Number of audit rows shown per incremental page inside [PairedTabPage]'s scroll container. */
internal const val AUDIT_PAGE_SIZE = 25

/** Next visible row count after requesting one more page of audit rows. */
internal fun nextAuditVisibleCount(
    current: Int,
    total: Int,
    pageSize: Int = AUDIT_PAGE_SIZE,
): Int = (current + pageSize).coerceAtMost(total)

/**
 * Every row a filter chose, in order, paged incrementally inside [PairedTabPage]'s outer scroll.
 *
 * Removing the nested fixed-height `verticalScroll` avoids a nested scroll trap at 200% font
 * scale while incremental paging keeps a diary with hundreds of queued events fast to compose.
 */
@Composable
internal fun AuditRows(
    rows: List<DiaryAudit.RowReport>,
    expanded: Set<String>,
    onToggle: (String) -> Unit,
) {
    if (rows.isEmpty()) {
        Text("No rows match this view.", style = MaterialTheme.typography.bodySmall)
        return
    }
    var visibleCount by remember(rows) { mutableIntStateOf(AUDIT_PAGE_SIZE.coerceAtMost(rows.size)) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
    ) {
        rows.take(visibleCount).forEach { row ->
            val key = "${row.table}:${row.rowId}"
            AuditRow(
                row = row,
                expanded = key in expanded,
                onToggle = { onToggle(key) },
            )
        }
        val remaining = rows.size - visibleCount
        if (remaining > 0) {
            PdSecondaryButton(
                label = "Show more rows ($remaining remaining)",
                onClick = { visibleCount = nextAuditVisibleCount(visibleCount, rows.size) },
            )
        }
    }
}

/**
 * One row: the sentence, the state, and the details on request.
 *
 * Collapsed, it is the sentence and two badges -- the integrity and the signature -- so the
 * list can be skimmed. Expanded, it is every column of the table and every key of the payload,
 * verbatim: nothing is dropped because it looked uninteresting, and an unknown key is marked
 * as one rather than hidden.
 */
@Composable
internal fun AuditRow(
    row: DiaryAudit.RowReport,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
        Row(horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm)) {
            Text(
                row.integrity.glyph,
                modifier = Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.titleMedium,
            )
            Text(row.sentence, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm)) {
            PdStatusBadge(label = row.integrity.word, tone = row.integrity.tone())
            PdStatusBadge(label = "signature ${row.signature.word}", tone = row.signature.tone())
            Text("${row.table} ${row.rowId}", style = MaterialTheme.typography.labelMedium)
        }
        androidx.compose.material3.TextButton(
            onClick = onToggle,
            modifier =
                Modifier
                    .minimumTouchTarget()
                    .semantics {
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                    },
        ) {
            Text(if (expanded) "Hide details" else "Show details")
        }
        if (expanded) AuditDetails(row)
    }
}

/** The tone for an integrity answer: the shape and the glyph are in the badge, the tone adds the container. */
internal fun DiaryAudit.Integrity.tone(): PdBadgeTone =
    when (this) {
        DiaryAudit.Integrity.INTACT -> PdBadgeTone.Ok
        DiaryAudit.Integrity.BROKEN -> PdBadgeTone.Bad
        DiaryAudit.Integrity.UNCHECKED -> PdBadgeTone.Neutral
        DiaryAudit.Integrity.EMPTY -> PdBadgeTone.Warn
    }

/** The tone for a signature answer: only a failed check is a warning. */
internal fun DiaryAudit.Signature.tone(): PdBadgeTone =
    when (this) {
        DiaryAudit.Signature.VERIFIED -> PdBadgeTone.Ok
        DiaryAudit.Signature.NOT_VERIFIED -> PdBadgeTone.Bad
        DiaryAudit.Signature.KEY_UNKNOWN -> PdBadgeTone.Warn
        DiaryAudit.Signature.UNCHECKABLE -> PdBadgeTone.Neutral
        DiaryAudit.Signature.NOT_SIGNED -> PdBadgeTone.Neutral
    }
