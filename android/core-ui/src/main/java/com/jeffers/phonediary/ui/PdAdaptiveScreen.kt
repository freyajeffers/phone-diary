package com.jeffers.phonediary.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Default upper bound for a single pinned banner slot relative to the viewport height. */
const val PD_ADAPTIVE_BANNER_MAX_FRACTION = 0.4f

/** Default upper bound for a single pinned footer slot relative to the viewport height. */
const val PD_ADAPTIVE_FOOTER_MAX_FRACTION = 0.45f

/** Maximum combined height fraction when both a top banner and a bottom footer are present. */
private const val PD_ADAPTIVE_COMBINED_MAX_FRACTION = 0.7f

/**
 * The maximum height a pinned banner or footer slot may take inside a viewport of
 * [availableHeight].
 *
 * Pure so JVM unit tests can assert the arithmetic directly without a Compose runtime.
 * Clamping [fraction] to `0f..1f` and guarding against non-positive heights keeps the bound
 * well-defined even during zero-size layout passes.
 */
fun pdAdaptiveSlotMaxHeight(
    availableHeight: Dp,
    fraction: Float,
): Dp {
    if (availableHeight <= 0.dp) return 0.dp
    val clamped = fraction.coerceIn(0f, 1f)
    return availableHeight * clamped
}

/**
 * Coordinates an optional top banner, a flexible main content region, and an optional bottom
 * footer so pinned chrome cannot squeeze main content or clip controls at 200% font scale.
 *
 * Each pinned slot wraps its natural height when it fits and scrolls vertically once it
 * reaches its height cap, leaving the weighted [content] region with guaranteed vertical
 * space even when large text and an open soft keyboard share a 360dp phone viewport.
 *
 * Insets are intentionally not applied here: [AppSurface] and [PdResponsiveFrame] already
 * apply the unified system-bar and IME inset once at the window frame.
 */
@Composable
fun PdAdaptiveScreen(
    modifier: Modifier = Modifier,
    topBanner: (@Composable () -> Unit)? = null,
    bottomFooter: (@Composable () -> Unit)? = null,
    topBannerMaxHeightFraction: Float = PD_ADAPTIVE_BANNER_MAX_FRACTION,
    bottomFooterMaxHeightFraction: Float = PD_ADAPTIVE_FOOTER_MAX_FRACTION,
    content: @Composable BoxScope.() -> Unit,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val availableHeight = maxHeight
        val hasBoth = topBanner != null && bottomFooter != null
        val requestedTop = topBannerMaxHeightFraction.coerceIn(0f, 1f)
        val requestedBottom = bottomFooterMaxHeightFraction.coerceIn(0f, 1f)
        val scale =
            if (hasBoth && requestedTop + requestedBottom > PD_ADAPTIVE_COMBINED_MAX_FRACTION) {
                PD_ADAPTIVE_COMBINED_MAX_FRACTION / (requestedTop + requestedBottom)
            } else {
                1f
            }
        val topCap = pdAdaptiveSlotMaxHeight(availableHeight, requestedTop * scale)
        val bottomCap = pdAdaptiveSlotMaxHeight(availableHeight, requestedBottom * scale)

        Column(modifier = Modifier.fillMaxSize()) {
            if (topBanner != null) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = topCap)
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
                content = content,
            )
            if (bottomFooter != null) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = bottomCap)
                            .verticalScroll(rememberScrollState()),
                ) {
                    bottomFooter()
                }
            }
        }
    }
}

/**
 * A [Surface] whose body scrolls vertically whenever its content exceeds the available height.
 *
 * Used by floating overlays and sheets (such as the QR scanner instruction card) whose text
 * and action controls would otherwise clip off-screen at 200% font scale.
 */
@Composable
fun PdScrollableSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RectangleShape,
    color: Color = MaterialTheme.colorScheme.surface,
    contentColor: Color = contentColorFor(color),
    contentPadding: PaddingValues = PaddingValues(PhoneDiarySpacing.Lg),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(PhoneDiarySpacing.Md),
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = shape,
        color = color,
        contentColor = contentColor,
    ) {
        Column(
            modifier =
                Modifier
                    .verticalScroll(scrollState)
                    .padding(contentPadding),
            verticalArrangement = verticalArrangement,
            content = content,
        )
    }
}
