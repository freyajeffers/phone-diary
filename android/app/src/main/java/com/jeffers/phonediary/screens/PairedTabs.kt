package com.jeffers.phonediary.screens

// The pages of a paired phone's home, the bottom icon bar that chooses between them, and the
// request that can choose one for the reader.

import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.SyncProblem
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.minimumTouchTarget

/**
 * One page of the paired home.
 */
enum class PairedTab(
    @StringRes val labelRes: Int,
    val icon: ImageVector,
) {
    Home(R.string.paired_tab_home, PairedTabIcons.Home),
    Diary(R.string.paired_tab_diary, PairedTabIcons.Diary),
    Recorded(R.string.paired_tab_recorded, PairedTabIcons.Recorded),
    Settings(R.string.paired_tab_settings, PairedTabIcons.Settings),
    About(R.string.paired_tab_about, PairedTabIcons.About),
}

private const val ICON_VIEWPORT = 24f
private const val ICON_STROKE = 1.75f

private object PairedTabIcons {
    private fun strokeIcon(
        name: String,
        draw: PathBuilder.() -> Unit,
    ): ImageVector =
        ImageVector
            .Builder(
                name = name,
                defaultWidth = ICON_VIEWPORT.dp,
                defaultHeight = ICON_VIEWPORT.dp,
                viewportWidth = ICON_VIEWPORT,
                viewportHeight = ICON_VIEWPORT,
            ).path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = ICON_STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = draw,
            ).build()

    val Home: ImageVector by lazy {
        strokeIcon("PairedTabHome") {
            moveTo(3f, 10.5f)
            lineTo(12f, 3.5f)
            lineTo(21f, 10.5f)
            moveTo(5.5f, 9f)
            verticalLineTo(20f)
            horizontalLineTo(18.5f)
            verticalLineTo(9f)
            moveTo(9.5f, 20f)
            verticalLineTo(14f)
            horizontalLineTo(14.5f)
            verticalLineTo(20f)
        }
    }

    val Diary: ImageVector by lazy {
        strokeIcon("PairedTabDiary") {
            moveTo(5f, 4f)
            horizontalLineTo(19f)
            verticalLineTo(20f)
            horizontalLineTo(5f)
            close()
            moveTo(8.5f, 9f)
            horizontalLineTo(15.5f)
            moveTo(8.5f, 13f)
            horizontalLineTo(15.5f)
            moveTo(8.5f, 17f)
            horizontalLineTo(12.5f)
        }
    }

    val Recorded: ImageVector by lazy {
        strokeIcon("PairedTabRecorded") {
            moveTo(12f, 3f)
            arcTo(9f, 9f, 0f, true, true, 11.99f, 3f)
            close()
            moveTo(8.5f, 12.2f)
            lineTo(10.8f, 14.5f)
            lineTo(15.8f, 9.5f)
        }
    }

    val Settings: ImageVector by lazy {
        strokeIcon("PairedTabSettings") {
            moveTo(12f, 8.5f)
            arcTo(3.5f, 3.5f, 0f, true, true, 11.99f, 8.5f)
            close()
            moveTo(12f, 3f)
            verticalLineTo(5.5f)
            moveTo(12f, 18.5f)
            verticalLineTo(21f)
            moveTo(3f, 12f)
            horizontalLineTo(5.5f)
            moveTo(18.5f, 12f)
            horizontalLineTo(21f)
            moveTo(5.6f, 5.6f)
            lineTo(7.4f, 7.4f)
            moveTo(16.6f, 16.6f)
            lineTo(18.4f, 18.4f)
            moveTo(18.4f, 5.6f)
            lineTo(16.6f, 7.4f)
            moveTo(7.4f, 16.6f)
            lineTo(5.6f, 18.4f)
        }
    }

    val About: ImageVector by lazy {
        strokeIcon("PairedTabAbout") {
            moveTo(12f, 3f)
            arcTo(9f, 9f, 0f, true, true, 11.99f, 3f)
            close()
            moveTo(12f, 11f)
            verticalLineTo(16.5f)
            moveTo(12f, 7.8f)
            verticalLineTo(8.2f)
        }
    }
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
 * Bottom navigation bar: one selectable icon-and-label tab per page in a wrapping [FlowRow],
 * keeping the 48dp touch floor, Role.Tab semantics, high-contrast selection border, and
 * non-color typography cues (semi-bold weight and underline) for every destination.
 */
@Composable
fun PairedTabStrip(
    selected: PairedTab,
    onSelect: (PairedTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabShape = RoundedCornerShape(16.dp)
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 3.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FlowRow(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .selectableGroup()
                        .padding(horizontal = PhoneDiarySpacing.Sm, vertical = PhoneDiarySpacing.Xs),
                horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
            ) {
                PairedTab.entries.forEach { tab ->
                    val isSelected = tab == selected
                    val indicatorColor =
                        if (isSelected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        }
                    val contentColor =
                        if (isSelected) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    val borderModifier =
                        if (isSelected) {
                            Modifier.border(
                                width = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                                shape = tabShape,
                            )
                        } else {
                            Modifier
                        }
                    Column(
                        modifier =
                            Modifier
                                .minimumTouchTarget()
                                .clip(tabShape)
                                .background(indicatorColor)
                                .then(borderModifier)
                                .selectable(selected = isSelected, role = Role.Tab, onClick = { onSelect(tab) })
                                .padding(horizontal = PhoneDiarySpacing.Sm, vertical = PhoneDiarySpacing.Sm),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
                    ) {
                        Icon(
                            imageVector = tab.icon,
                            contentDescription = null,
                            tint = contentColor,
                        )
                        Text(
                            text = stringResource(tab.labelRes),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            textDecoration = if (isSelected) TextDecoration.Underline else null,
                            color = contentColor,
                        )
                    }
                }
            }
        }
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
