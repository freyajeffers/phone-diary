package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// The page frame: how much of a window the app's words are allowed to use.
//
// Two facts about a phone application are decided here rather than in each screen. The
// first is that a line of text has a comfortable length: past a certain width a sentence
// stops being read and starts being tracked across, which on a tablet or an unfolded
// foldable is the whole difference between an app that looks made for the device and one
// that looks stretched across it. The second is that the window is edge to edge — W02-04
// gave it the whole screen so the warm paper runs behind the status bar — so content has to
// stay clear of the clock, the notch, the gesture bar and the keyboard, and it has to do so
// once, in one place, because a screen that inset itself as well would double every gap.
//
// Everything below is a deliberately small vocabulary: one width, one inset decision, one
// frame, one wrapping row. A screen chooses where it is drawn rather than re-deciding what
// a page is.

/**
 * The width a page's text column stops growing at on a *compact or medium* window.
 *
 * 600dp is the plan's number and it is also the boundary at which Android stops calling a
 * window *compact*: a phone is 360–430dp wide, so on a phone this cap never applies and the
 * screen is exactly the screen it always was, while a tablet or an unfolded foldable would
 * otherwise draw a 1,000dp line of 14sp body text — unreadable in the literal sense,
 * because the eye loses the line it is on when it returns to the left edge.
 *
 * Read from [PdMediumWidth] rather than written as a second literal: the page's measure and
 * the width bucket's first breakpoint are the same number by decision, and two constants
 * that happen to agree is how they stop agreeing. A `get()` rather than a stored value so
 * the initialisation order of two top-level properties in different files cannot matter.
 *
 * One declaration, named, so the two places that need it (the frame, and the test that
 * measures the frame's arithmetic) cannot disagree about which number a page is.
 */
val PdReadableWidth: Dp
    get() = PdMediumWidth

/**
 * The width a page's column stops growing at once the window is [PdWindowSizeClass.EXPANDED].
 *
 * A wide window is not one long line — it is two columns, and a column needs to be about as
 * wide as a phone before a card drawn for a phone still fits in it. 720dp gives the frame
 * 672dp of content after its own padding, which is two ~328dp columns at the kit's 16dp
 * gap: each of them within a few dp of the 360dp phone the card was designed on, and a
 * single-column sentence still under roughly seventy-five characters at the body size.
 *
 * 600dp stays the number below 840dp, because a tablet held in a narrow split screen or a
 * phone in landscape is still one column and the longer measure buys nothing there.
 */
val PdWideReadableWidth: Dp = 720.dp

/**
 * The width a page takes inside a window [available] dp wide.
 *
 * The bucket is taken from the same measurement when the caller does not name it, so
 * `pdPageWidth(1024.dp)` on a tablet answers with the wide column without the caller
 * having to classify the window first. A plain function rather than an inline `minOf` at
 * the call site, because this is the one decision — *a page stops at 600dp, or 720dp once
 * the window is expanded* — and a decision written as a function can be measured by the
 * JVM gate, which has no Compose test runtime to lay anything out in. `minOf` is total: a
 * window narrower than the column, or an empty one, is answered with its own width rather
 * than a number invented to be safe.
 */
fun pdPageWidth(
    available: Dp,
    sizeClass: PdWindowSizeClass = pdWindowSizeClass(available),
): Dp {
    val column = if (sizeClass.holdsTwoColumns) PdWideReadableWidth else PdReadableWidth
    // `minOf`, not a clamp: a window narrower than the column, or an empty one, is answered
    // with its own width rather than with a number invented to be safe.
    return minOf(available, column)
}

/**
 * The insets the page stays clear of, as one union.
 *
 * The plan names `navigationBarsPadding()` and `imePadding()`, and applying both in
 * sequence is the one thing this must not do: while the keyboard is open its inset reaches
 * the bottom of the window, navigation bar included, so padding for the bar and then for
 * the keys leaves a strip the height of the gesture area empty above them. A union pads
 * each pixel once, whether the keyboard is up or not — which is why the four bars are
 * spelled out here rather than handed to a single helper: a reader should be able to see
 * that the IME and the navigation bar are both in it, and that they are in it together.
 *
 * [WindowInsets.displayCutout][displayCutout] and [captionBar] are here for the same reason
 * they are in `safeDrawing`: a notch in landscape and a floating window's title bar are
 * drawn *over* the app, so a page that ignored them would put its first line under them.
 */
@Composable
fun pdWindowInsets(): WindowInsets {
    val bars = WindowInsets.statusBars.union(WindowInsets.navigationBars)
    val edges = bars.union(WindowInsets.displayCutout).union(WindowInsets.captionBar)
    return edges.union(WindowInsets.ime)
}

/**
 * Draws [content] in the page: a reading column, centred, clear of the window's furniture.
 *
 * This is the app's window rather than a screen's decoration, and it is why every screen
 * can be written as though it owned a phone: it says `fillMaxWidth()` and gets the column,
 * and whatever space is left beside it on a wide device stays the page's own background.
 * The content is measured *inside* the column, so a `verticalScroll` in a screen scrolls
 * the column rather than the window — the difference shows when the keyboard opens, since
 * an edge-to-edge window does not resize and the scroll area does.
 *
 * The width comes from [pdPageWidth] and the window's own measurement rather than from a
 * padding trick, so a 1,200dp tablet gets a 600dp page centred in it and a 360dp phone gets
 * all 360dp.
 */
@Composable
fun PdResponsiveFrame(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(
        modifier =
            modifier
                .fillMaxSize()
                .windowInsetsPadding(pdWindowInsets()),
        contentAlignment = Alignment.TopCenter,
    ) {
        // Measured once, here, and handed down: the window is the frame's business, and a
        // card wall three composables below asks the composition local rather than
        // re-measuring the same constraint.
        val sizeClass = pdWindowSizeClass(maxWidth)
        CompositionLocalProvider(LocalPdWindowSizeClass provides sizeClass) {
            Box(
                modifier =
                    Modifier
                        .width(pdPageWidth(maxWidth, sizeClass))
                        .fillMaxHeight(),
            ) {
                content()
            }
        }
    }
}

/**
 * A row of actions that wraps instead of clipping.
 *
 * Two 48dp buttons and their gap fit a 360dp phone at the default text size and stop
 * fitting at 200% — which is not an exotic setting: Android offers it as *Largest* in
 * accessibility settings, and the parent who chose it is exactly the person who cannot read
 * a label cut off at the screen's edge. A `Row` clips, keeping the first child and losing
 * the rest; [FlowRow] measures each child and drops the overflow onto the next line, so the
 * second action keeps its whole label and its whole 48dp target.
 *
 * The two gaps are the plan's numbers through the shared scale: 12dp between actions on one
 * line, 8dp between lines. `PdActionFlow` exists so that "a pair of buttons at the bottom of
 * a card" has one answer at the seventh call site, rather than each screen deciding for
 * itself whether it has room.
 */
@Composable
fun PdActionFlow(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
    ) {
        content()
    }
}
