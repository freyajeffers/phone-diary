package com.jeffers.phonediary.screens

// The pages of a paired phone's home, the strip that chooses between them, and the request
// that can choose one for the reader.
//
// The home used to be one column: six cards and then every surface under them — the name, the
// copy, the proof card, device management, consent, re-pairing, backup, sneakernet and the
// licences — in an order that was a contract only because a test read it. At 200% type that is
// a page nobody can find anything on, and "where do I see what was recorded" had the same
// answer as "where do I pair this phone again". A tab is a page the reader chooses; each page
// keeps its own order, and `PairedTabsContractTest` holds the set together.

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
 *
 * [Home] first because it is where a phone that was just opened lands, and it is the page that
 * answers the first question ("what state am I in?"). [Diary] is second and is the page a
 * notice opens on: it is what the app records, and the one page that must exist.
 */
enum class PairedTab(
    val label: String,
) {
    Home("Home"),
    Diary("Diary"),
    Recorded("Recorded"),
    Settings("Settings"),
    About("About"),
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
        /** The extra MainActivity reads. Not an action: extras survive a PendingIntent update. */
        const val EXTRA_TAB = "com.jeffers.phonediary.extra.TAB"

        /**
         * The action that keeps this intent's PendingIntent its own.
         *
         * `Intent.filterEquals` ignores extras, so an intent that differs from another only
         * by [EXTRA_TAB] is the *same* PendingIntent: with `FLAG_UPDATE_CURRENT` whichever was
         * built last rewrites the extras of the one shared record, and the media-capture
         * service's notification (same component, same request code) would silently take the
         * tab away. An action is part of the identity, so this one is separate.
         */
        const val ACTION_OPEN_DIARY = "com.jeffers.phonediary.action.OPEN_DIARY"

        const val DIARY = "diary"

        /** The page a stored request names. Pure, so the mapping is a JVM test. */
        fun tabFor(requested: String?): PairedTab? = if (requested == DIARY) PairedTab.Diary else null

        /** [intent] marked so that tapping it opens the diary page. */
        fun openDiary(intent: Intent): Intent =
            intent
                .setAction(ACTION_OPEN_DIARY)
                .putExtra(EXTRA_TAB, DIARY)

        /** What [intent] asks for, or null when it asks for nothing. */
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
 * puts three of the five off-screen behind a swipe. The repository's answer to the same
 * problem for chips is a `FlowRow` (see `PdActionFlow`), and it is the right one here too:
 * every page stays on screen, each label keeps its whole word, and the strip grows downwards
 * instead of sideways.
 *
 * Each tab is `selectable` with `Role.Tab` — that is what puts "selected" in front of the name
 * for TalkBack and what makes the group announce itself as a tab list — and carries the kit's
 * 48dp floor, because a tab is a control a finger presses. Selected is said three ways, never
 * by colour alone: the weight, the underline, and the spoken selected state.
 */
@Composable
fun PairedTabStrip(
    selected: PairedTab,
    onSelect: (PairedTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
    ) {
        PairedTab.entries.forEach { tab ->
            val isSelected = tab == selected
            // One chain, one call per line: the selectable is the semantics (role and state)
            // and the padding is only the target's breathing room around it.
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
                    if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * One tab's page: a scrolling column of cards, with the same margins the single screen had.
 *
 * Every page scrolls on its own rather than the screen scrolling around the strip, so the
 * strip stays where the reader left it and a long page cannot push the navigation out of
 * reach. That is the whole reason the tabs are a `Column` with a weighted content slot.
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

/**
 * Whether this phone's place in the family is in question.
 *
 * One decision, read by the page that draws the banner and the page that only needs to know
 * whether to speak hopefully. It is `SyncProblem`'s answer, not a second opinion: the same
 * effective problem and the same blocking rule the banner already classifies.
 */
internal fun Enrollment.placeIsInQuestion(): Boolean =
    SyncProblem.isBlocking(
        SyncProblem.effective(syncProblem, lastSyncAtEpochMillis, policyRevision),
    )
