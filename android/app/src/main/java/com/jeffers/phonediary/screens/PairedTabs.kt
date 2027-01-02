package com.jeffers.phonediary.screens

// The pages of a paired phone's home, the wrapping tab strip that chooses between them, and the
// request that can choose one for the reader.

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.SyncProblem
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.minimumTouchTarget

/**
 * One page of the paired home.
 */
enum class PairedTab(
    val label: String,
) {
    Home("Home"),
    Diary("Diary"),
    PrivacyConsent("Privacy & Consent"),
    Settings("Settings"),
}

/**
 * A page a launch intent asked for, and which request it was.
 */
data class PairedTabRequest(
    val tab: PairedTab,
    val serial: Long,
) {
    companion object {
        const val EXTRA_TAB = "com.jeffers.phonediary.extra.TAB"
        const val ACTION_OPEN_DIARY = "com.jeffers.phonediary.action.OPEN_DIARY"
        const val DIARY = "diary"

        fun tabFor(requested: String?): PairedTab? = if (requested == DIARY) PairedTab.Diary else null

        fun openDiary(intent: Intent): Intent =
            intent
                .setAction(ACTION_OPEN_DIARY)
                .putExtra(EXTRA_TAB, DIARY)

        fun from(
            intent: Intent?,
            serial: Long = 0L,
        ): PairedTabRequest? = tabFor(intent?.getStringExtra(EXTRA_TAB))?.let { tab -> PairedTabRequest(tab, serial) }
    }
}

/**
 * Top wrapping tab strip: one selectable control per page, wrapping cleanly in a [FlowRow]
 * instead of clipping at 200% font scale on narrow displays. Keeps the 48dp touch floor,
 * [Role.Tab] semantics, and multi-channel selection cues (weight, underline, colour, and spoken
 * selected state).
 */
@Composable
fun PairedTabStrip(
    selected: PairedTab,
    onSelect: (PairedTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        FlowRow(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .padding(horizontal = PhoneDiarySpacing.Md, vertical = PhoneDiarySpacing.Xs),
            horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
        ) {
            PairedTab.entries.forEach { tab ->
                val isSelected = tab == selected
                val tabTarget =
                    Modifier
                        .minimumTouchTarget()
                        .selectable(selected = isSelected, role = Role.Tab, onClick = { onSelect(tab) })
                        .padding(horizontal = PhoneDiarySpacing.Md, vertical = PhoneDiarySpacing.Sm)
                Text(
                    text = tab.label,
                    modifier = tabTarget,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    textDecoration = if (isSelected) TextDecoration.Underline else null,
                    color =
                        if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/**
 * One tab's page: a scrolling column of cards, with the same margins the single screen had.
 */
@Composable
fun PairedTabPage(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(PhoneDiarySpacing.Xl),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
        content = content,
    )
}

internal fun Enrollment.placeIsInQuestion(): Boolean =
    SyncProblem.isBlocking(
        SyncProblem.effective(syncProblem, lastSyncAtEpochMillis, policyRevision),
    )
