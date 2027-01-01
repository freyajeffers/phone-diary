package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Maximum fraction of viewport height a single banner or footer may consume before scrolling. */
internal const val PD_ADAPTIVE_CHROME_MAX_FRACTION = 0.45f

/** Minimum allowed chrome fraction so a banner or footer always stays legible and scrollable. */
internal const val PD_ADAPTIVE_CHROME_MIN_FRACTION = 0.2f

/** Upper clamp for chrome fraction so the primary content pane always retains viewport space. */
internal const val PD_ADAPTIVE_CHROME_FRACTION_CEILING = 0.6f

/**
 * Computes the bounded maximum height for a [PdAdaptiveScreen] banner or footer slot.
 *
 * When both a top banner and a bottom footer are present, the chrome budget is shared equally
 * so the primary content pane between them never collapses to zero height at 200% font scale
 * or while the soft keyboard is open.
 */
fun pdAdaptiveChromeHeight(
    availableHeight: Dp,
    maxFraction: Float = PD_ADAPTIVE_CHROME_MAX_FRACTION,
    hasBothChrome: Boolean = false,
): Dp {
    if (availableHeight <= 0.dp) return 0.dp
    val clamped = maxFraction.coerceIn(PD_ADAPTIVE_CHROME_MIN_FRACTION, PD_ADAPTIVE_CHROME_FRACTION_CEILING)
    val effectiveFraction = if (hasBothChrome) clamped / 2f else clamped
    return availableHeight * effectiveFraction
}

/**
 * Coordinates an optional [topBanner], primary [content], and optional [bottomFooter] inside a
 * bounded viewport without applying duplicate window insets (which live in [PdResponsiveFrame]).
 *
 * At 200% font scale or when the soft keyboard opens, tall banners (such as an F-Droid update
 * card) and expandable footers (such as break-glass entry) scroll inside their own bounded
 * regions instead of clipping controls or pushing [content] off-screen.
 */
@Composable
fun PdAdaptiveScreen(
    modifier: Modifier = Modifier,
    topBanner: (@Composable () -> Unit)? = null,
    bottomFooter: (@Composable () -> Unit)? = null,
    topBannerMaxFraction: Float = PD_ADAPTIVE_CHROME_MAX_FRACTION,
    bottomFooterMaxFraction: Float = PD_ADAPTIVE_CHROME_MAX_FRACTION,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val hasBothChrome = topBanner != null && bottomFooter != null
        val topMaxHeight = pdAdaptiveChromeHeight(maxHeight, topBannerMaxFraction, hasBothChrome)
        val bottomMaxHeight = pdAdaptiveChromeHeight(maxHeight, bottomFooterMaxFraction, hasBothChrome)

        Column(modifier = Modifier.fillMaxSize()) {
            if (topBanner != null) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = topMaxHeight)
                            .verticalScroll(rememberScrollState()),
                ) {
                    topBanner()
                }
            }
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
            ) {
                content()
            }
            if (bottomFooter != null) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = bottomMaxHeight)
                            .verticalScroll(rememberScrollState()),
                ) {
                    bottomFooter()
                }
            }
        }
    }
}

/**
 * A [Surface] whose body scrolls vertically when content grows taller than its container
 * (for example, floating overlays at 200% font scale).
 */
@Composable
fun PdScrollableSurface(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.surface,
    contentColor: Color = contentColorFor(color),
    shape: Shape = MaterialTheme.shapes.medium,
    contentPadding: PaddingValues = PaddingValues(PhoneDiarySpacing.Lg),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(PhoneDiarySpacing.Md),
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier,
        color = color,
        contentColor = contentColor,
        shape = shape,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(contentPadding),
            verticalArrangement = verticalArrangement,
            content = content,
        )
    }
}
