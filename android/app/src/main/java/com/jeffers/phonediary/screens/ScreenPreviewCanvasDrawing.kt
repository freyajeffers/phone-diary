package com.jeffers.phonediary.screens

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.max
import kotlin.math.min

private fun roleOf(element: ScreenPreviewPlacement): String = element.role.lowercase()

private fun DrawScope.hatch(
    rect: ScreenPreviewGeometry,
    color: Color,
) {
    val step = 8f
    clipRect(
        left = rect.x,
        top = rect.y,
        right = rect.x + rect.width,
        bottom = rect.y + rect.height,
    ) {
        var start = rect.x - rect.height
        while (start < rect.x + rect.width) {
            drawLine(
                color = color,
                start = Offset(start, rect.y),
                end = Offset(start + rect.height, rect.y + rect.height),
                strokeWidth = 1f,
            )
            start += step
        }
    }
}

internal fun DrawScope.drawRole(
    element: ScreenPreviewPlacement,
    colors: ColorScheme,
    textMeasurer: TextMeasurer,
    labelStyle: TextStyle,
) {
    val rect =
        Rect(
            element.canvas.x,
            element.canvas.y,
            element.canvas.x + element.canvas.width,
            element.canvas.y + element.canvas.height,
        )
    if (rect.width <= 0f || rect.height <= 0f) return
    val role = roleOf(element)
    val outline = colors.outline
    val fill = colors.surface
    val accent = colors.primary
    when {
        role in roleHatching -> {
            drawRect(fill, rect.topLeft, rect.size)
            if (element.text.isNullOrBlank()) {
                hatch(element.canvas, outline)
            }
            drawRect(outline, rect.topLeft, rect.size, style = Stroke(1f))
        }
        role == "fab" -> {
            drawCircle(fill, min(rect.width, rect.height) / 2f, rect.center)
            drawCircle(outline, min(rect.width, rect.height) / 2f, rect.center, style = Stroke(1.5f))
        }
        role == "btn" -> {
            drawRoundRect(fill, rect.topLeft, rect.size, CornerRadius(6f, 6f))
            drawRoundRect(outline, rect.topLeft, rect.size, CornerRadius(6f, 6f), style = Stroke(1.5f))
        }
        role == "edit" -> {
            drawRoundRect(fill, rect.topLeft, rect.size, CornerRadius(3f, 3f))
            drawRoundRect(outline, rect.topLeft, rect.size, CornerRadius(3f, 3f), style = Stroke(1.5f))
            drawLine(accent, Offset(rect.left + 4f, rect.bottom - 4f), Offset(rect.right - 4f, rect.bottom - 4f))
        }
        role == "txt" -> {
            if (!element.text.isNullOrBlank()) {
                drawRoundRect(fill, rect.topLeft, rect.size, CornerRadius(2f, 2f))
                drawRoundRect(outline, rect.topLeft, rect.size, CornerRadius(2f, 2f), style = Stroke(1f))
            } else {
                val lineHeight = max(2f, rect.height / 5f)
                drawRoundRect(
                    accent,
                    Offset(rect.left, rect.top + lineHeight),
                    Size(rect.width, lineHeight),
                    CornerRadius(1f, 1f),
                )
                if (rect.height > 8f) {
                    drawRoundRect(
                        outline,
                        Offset(rect.left, rect.top + lineHeight * 3f),
                        Size(rect.width * .7f, lineHeight),
                        CornerRadius(1f, 1f),
                    )
                }
            }
        }
        role == "chk" -> {
            drawRect(fill, rect.topLeft, rect.size)
            drawRect(outline, rect.topLeft, rect.size, style = Stroke(1.5f))
            val path =
                Path().apply {
                    moveTo(rect.left + rect.width * .2f, rect.center.y)
                    lineTo(rect.left + rect.width * .43f, rect.bottom - rect.height * .2f)
                    lineTo(rect.right - rect.width * .15f, rect.top + rect.height * .2f)
                }
            drawPath(path, accent, style = Stroke(1.5f, cap = StrokeCap.Round))
        }
        role == "sw" -> {
            val radius = CornerRadius(rect.height / 2f, rect.height / 2f)
            drawRoundRect(fill, rect.topLeft, rect.size, radius)
            drawRoundRect(outline, rect.topLeft, rect.size, radius, style = Stroke(1.5f))
            drawCircle(accent, max(1f, rect.height / 2f - 2f), Offset(rect.right - rect.height / 2f, rect.center.y))
        }
        role == "rad" -> {
            drawCircle(fill, min(rect.width, rect.height) / 2f, rect.center)
            drawCircle(outline, min(rect.width, rect.height) / 2f, rect.center, style = Stroke(1.5f))
            drawCircle(accent, min(rect.width, rect.height) / 4f, rect.center)
        }
        role == "rng" -> {
            drawLine(outline, Offset(rect.left, rect.center.y), Offset(rect.right, rect.center.y), strokeWidth = 2f)
            drawCircle(accent, max(2f, rect.height / 3f), rect.center)
        }
        else -> drawRoundRect(outline, rect.topLeft, rect.size, CornerRadius(2f, 2f), style = Stroke(1f))
    }
    drawRoleLabel(rect, element.text, textMeasurer, labelStyle)
}

private fun DrawScope.drawRoleLabel(
    rect: Rect,
    label: String?,
    textMeasurer: TextMeasurer,
    labelStyle: TextStyle,
) {
    if (label.isNullOrBlank() || rect.width <= 4f || rect.height <= 4f) return
    clipRect(
        left = rect.left,
        top = rect.top,
        right = rect.right,
        bottom = rect.bottom,
    ) {
        drawText(
            textMeasurer = textMeasurer,
            text = label,
            topLeft = Offset(rect.left + 2f, rect.top + 1f),
            style = labelStyle,
            overflow = TextOverflow.Ellipsis,
            maxLines = 2,
            size = Size(rect.width - 4f, rect.height - 2f),
        )
    }
}

internal fun DrawScope.drawGap(
    gap: ScreenPreviewGeometry,
    colors: ColorScheme,
) {
    if (!gap.isDrawable()) return
    val center = Offset(gap.x + gap.width / 2f, gap.y + gap.height / 2f)
    val radius = min(8f, min(gap.width, gap.height) / 2f)
    drawCircle(colors.surface, radius, center)
    drawCircle(colors.outline, radius, center, style = Stroke(1f))
    // The marker is a deliberately content-free '?' for an uncertain geometry gap.
    val mark = colors.outline
    drawArc(
        mark,
        -60f,
        220f,
        false,
        center - Offset(radius / 2f, radius / 2f),
        Size(radius, radius),
        style = Stroke(1f, cap = StrokeCap.Round),
    )
    drawLine(
        mark,
        Offset(center.x + radius / 4f, center.y + radius / 4f),
        Offset(center.x + radius / 4f, center.y + radius / 2f),
        1f,
        cap = StrokeCap.Round,
    )
    drawCircle(mark, .7f, Offset(center.x + radius / 4f, center.y + radius * .7f))
}
