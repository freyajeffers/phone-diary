package com.jeffers.phonediary.ui

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.material3.ripple
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.launch

/**
 * Theme-wide focus and touch indication for Phone Diary controls.
 *
 * Installed via `LocalIndication` inside [PhoneDiaryTheme], this factory delegates press,
 * hover, and drag feedback to Material 3's [ripple] while filtering out Material's faint
 * focus overlay and drawing a high-contrast 3dp focus ring in
 * [PhoneDiaryExtendedColors.focus] paired with an inner contrasting halo so focus remains
 * visible on filled primary buttons where `primary` equals `focus`.
 */
class PhoneDiaryFocusIndication(
    private val focusColor: Color = Color.Unspecified,
    private val haloColor: Color = Color.Unspecified,
    private val rippleIndication: IndicationNodeFactory = ripple(),
) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        PhoneDiaryFocusIndicationNode(
            interactionSource = interactionSource,
            focusColor = focusColor,
            haloColor = haloColor,
            rippleIndication = rippleIndication,
        )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PhoneDiaryFocusIndication) return false
        return focusColor == other.focusColor &&
            haloColor == other.haloColor &&
            rippleIndication == other.rippleIndication
    }

    override fun hashCode(): Int {
        var result = focusColor.hashCode()
        result = 31 * result + haloColor.hashCode()
        result = 31 * result + rippleIndication.hashCode()
        return result
    }
}

private class PhoneDiaryFocusIndicationNode(
    interactionSource: InteractionSource,
    focusColor: Color,
    haloColor: Color,
    rippleIndication: IndicationNodeFactory,
) : DelegatingNode() {
    init {
        delegate(
            FocusRingDrawNode(
                interactionSource = interactionSource,
                focusColor = focusColor,
                haloColor = haloColor,
            ),
        )
        delegate(rippleIndication.create(NonFocusInteractionSource(interactionSource)))
    }
}

private class FocusRingDrawNode(
    private val interactionSource: InteractionSource,
    private val focusColor: Color,
    private val haloColor: Color,
) : Modifier.Node(),
    DrawModifierNode,
    CompositionLocalConsumerModifierNode {
    private var isFocused = false

    override fun onAttach() {
        coroutineScope.launch {
            var focusCount = 0
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is FocusInteraction.Focus -> focusCount++
                    is FocusInteraction.Unfocus -> focusCount = (focusCount - 1).coerceAtLeast(0)
                }
                val focusedNow = focusCount > 0
                if (isFocused != focusedNow) {
                    isFocused = focusedNow
                    invalidateDraw()
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!isFocused) return

        val strokePx = PdComponentMetrics.FocusRingStroke.toPx()
        if (size.width <= strokePx || size.height <= strokePx) return

        val resolvedFocusColor =
            if (focusColor != Color.Unspecified) {
                focusColor
            } else {
                currentValueOf(LocalPhoneDiaryExtendedColors).focus
            }
        val baseRadius = PhoneDiaryRadii.Md.toPx().coerceAtMost(minOf(size.width, size.height) / 2f)

        val haloStrokePx = PdComponentMetrics.FocusRingHaloStroke.toPx()
        val haloInset = strokePx + haloStrokePx / 2f
        if (haloColor != Color.Unspecified &&
            size.width > haloInset * 2f &&
            size.height > haloInset * 2f
        ) {
            val haloRadius = (baseRadius - haloInset).coerceAtLeast(0f)
            drawRoundRect(
                color = haloColor,
                topLeft = Offset(haloInset, haloInset),
                size = Size(size.width - haloInset * 2f, size.height - haloInset * 2f),
                cornerRadius = CornerRadius(haloRadius, haloRadius),
                style = Stroke(width = haloStrokePx),
            )
        }

        val halfStroke = strokePx / 2f
        val outerRadius = (baseRadius - halfStroke).coerceAtLeast(0f)
        drawRoundRect(
            color = resolvedFocusColor,
            topLeft = Offset(halfStroke, halfStroke),
            size = Size(size.width - strokePx, size.height - strokePx),
            cornerRadius = CornerRadius(outerRadius, outerRadius),
            style = Stroke(width = strokePx),
        )
    }
}

private class NonFocusInteractionSource(
    private val delegate: InteractionSource,
) : InteractionSource {
    override val interactions: Flow<Interaction> =
        delegate.interactions.filterNot { it is FocusInteraction }
}
