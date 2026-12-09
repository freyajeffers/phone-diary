package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// How big the window is, in the one vocabulary the platform and this app share.
//
// A phone application has a second device it was never tested on: itself, unfolded. A
// foldable is a 360dp phone and a 700dp tablet within the same session, and a tablet in
// split screen is a 600dp window on a 1,200dp screen. The app's answer until now was the
// reading column — a page stops growing at 600dp and is centred — which keeps a line of
// text readable everywhere but leaves a tablet's margins empty. That is a correct default
// and a poor answer to "the window is now wide": a card wall, a status list and a pair of
// buttons are all things a wide window can hold two of.
//
// The buckets are Material 3's width classes, unchanged: 600dp is where Android stops
// calling a window compact, 840dp is where it stops calling it medium, and 1,200dp and
// 1,600dp are the large-screen steps above that. They are also the numbers this app's
// tests already use (320, 360, 600, 840, 1,024), so a test that renders a width is
// speaking the same language as the code that reacts to it.
//
// Deliberately *not* `androidx.compose.material3.windowsizeclass`: that artifact's
// `calculateWindowSizeClass()` needs an Activity, and its width classes are computed from
// `WindowMetrics` rather than from the constraint the content is actually laid out in.
// Here the class comes from the frame's own `maxWidth`, which is the width the content
// really has — inside split screen, inside a freeform window, and inside a test.

/**
 * The window's width, in Material 3's buckets.
 *
 * Names rather than numbers, because a screen asks "may I draw two columns" and not
 * "is the window wider than 840dp". [COMPACT] is a phone held upright, [MEDIUM] is a
 * large phone or a tablet in a narrow split, [EXPANDED] is a tablet or an unfolded
 * foldable, and [LARGE]/[EXTRA_LARGE] are desktop windows and the widest tablets.
 */
enum class PdWindowSizeClass {
    COMPACT,
    MEDIUM,
    EXPANDED,
    LARGE,
    EXTRA_LARGE,
}

/** The bucket a window [width] dp wide falls in. Total: every width, including 0, answers. */
fun pdWindowSizeClass(width: Dp): PdWindowSizeClass =
    when {
        width < PdMediumWidth -> PdWindowSizeClass.COMPACT
        width < PdExpandedWidth -> PdWindowSizeClass.MEDIUM
        width < PdLargeWidth -> PdWindowSizeClass.EXPANDED
        width < PdExtraLargeWidth -> PdWindowSizeClass.LARGE
        else -> PdWindowSizeClass.EXTRA_LARGE
    }

/**
 * How many cards this bucket can hold side by side.
 *
 * One below [PdWindowSizeClass.EXPANDED] — a medium window is a phone in landscape, and
 * two half-width cards there would be narrower than the phone's own page. Two from
 * EXPANDED up: at 840dp with the page's own inner margins that is two ~390dp columns,
 * which is the width a card is drawn for on a phone, not a squeezed one.
 *
 * A third column is not offered, and the reason is content rather than space: the widest
 * thing this app draws is a sentence about an app's remaining time, and three columns of
 * that on a 1,600dp desktop window is a wall of two-line cards.
 */
fun pdCardColumns(size: PdWindowSizeClass): Int =
    when (size) {
        PdWindowSizeClass.COMPACT, PdWindowSizeClass.MEDIUM -> 1
        PdWindowSizeClass.EXPANDED, PdWindowSizeClass.LARGE, PdWindowSizeClass.EXTRA_LARGE -> 2
    }

/**
 * Whether this bucket can hold two columns.
 *
 * The same answer [pdCardColumns] gives, asked as a question rather than read as a count,
 * so the page width and the card wall cannot disagree about which windows are wide.
 */
val PdWindowSizeClass.holdsTwoColumns: Boolean
    get() = pdCardColumns(this) > 1

/**
 * The bucket of the window the content is drawn in, provided by [PdResponsiveFrame].
 *
 * A composition local rather than a parameter threaded through every screen: the frame is
 * the only thing that measures the window, and a screen that wanted to know would
 * otherwise have to be handed a number by its caller until every caller remembered to.
 * The default is [PdWindowSizeClass.COMPACT] because a composable rendered outside the
 * frame (a preview, a unit test) has no window to speak of, and a phone layout is the
 * conservative answer.
 */
val LocalPdWindowSizeClass: ProvidableCompositionLocal<PdWindowSizeClass> =
    staticCompositionLocalOf { PdWindowSizeClass.COMPACT }

/**
 * Lays [content] out as a wall of cards: one per row on a phone, two from 840dp up.
 *
 * The column count comes from the window, not from the caller, so every screen that uses
 * this adapts together and a new breakpoint is one edit. Each child takes
 * `Modifier.weight(1f)` — [content] is a `FlowRowScope`, so the modifier resolves against
 * the row the card is in — and an odd number of cards leaves the last one half-width
 * rather than stretching it, which is why the row is not a `Row` of pairs.
 *
 * Reading order is the declaration order, in the semantics tree as well as on screen: a
 * screen reader walks the cards in the order the code lists them, not left-to-right across
 * rows, which is the same promise a one-column layout makes.
 */
@Composable
fun PdCardColumns(
    modifier: Modifier = Modifier,
    content: @Composable FlowRowScope.() -> Unit,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
        maxItemsInEachRow = pdCardColumns(LocalPdWindowSizeClass.current),
        content = content,
    )
}

/** Material 3's first breakpoint: below this a window is compact. */
val PdMediumWidth: Dp = 600.dp

/** Material 3's second breakpoint: below this a window is medium. */
val PdExpandedWidth: Dp = 840.dp

/** Material 3's third breakpoint. */
val PdLargeWidth: Dp = 1200.dp

/** Material 3's fourth breakpoint. */
val PdExtraLargeWidth: Dp = 1600.dp
