package com.jeffers.phonediary.screens

// The pages of a paired phone's home, the top tab strip that chooses between them, and the
// request that can choose one for the reader.

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
    Settings("Settings"),
}

/**
 * A page a launch intent asked for, and which request it was.
 *
 * The [serial] is what makes a request a request rather than a default: the strip's selected
 * page is saveable, so a rotation restores it, and an effect keyed on the tab alone would run
 * again after every rotation and drag the reader back. Keyed on a number the activity only
 * increments when an intent actually arrives, a rotation is not a new request and a
 * notification tapped while the app is open is.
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
 * The tab strip: one selectable control per page, wrapping rather than clipping.
 *
 * Material's `PrimaryTabRow` shares its width equally between tabs, which at 200% type on a
 * 320dp phone is a row of labels cut in half; `PrimaryScrollableTabRow` keeps the labels but
 * puts tabs off-screen behind a swipe. Using a `FlowRow` keeps every page on screen, preserves
 * each whole word, and grows downwards instead of clipping sideways.
 *
 * Each tab is `selectable` with `Role.Tab` and carries the kit's 48dp floor. Selected state is
 * indicated by weight, underline, and spoken selected state — never colour alone.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PairedTabStrip(
    selected: PairedTab,
    onSelect: (PairedTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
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
