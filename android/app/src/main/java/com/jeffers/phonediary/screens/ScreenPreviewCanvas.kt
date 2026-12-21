package com.jeffers.phonediary.screens

import androidx.compose.foundation.Canvas
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.serialization.json.JsonObject
import kotlin.math.max
import kotlin.math.min

private val roleHatching = setOf("img", "surf", "vid", "web")
private val bandRoles = setOf("sys", "ime")
private const val MIN_VISIBLE_SIZE = 2f

private fun mapGeometry(
    geometry: ScreenPreviewGeometry,
    transform: ScaleTransform,
): ScreenPreviewGeometry {
    val safe = safeGeometry(geometry)
    if (!transform.isDrawable || !safe.isDrawable()) return ScreenPreviewGeometry(0f, 0f, 0f, 0f)
    val width = max(MIN_VISIBLE_SIZE, safe.width * transform.scale)
    val height = max(MIN_VISIBLE_SIZE, safe.height * transform.scale)
    val centerX = transform.offsetX + (safe.x + safe.width / 2f) * transform.scale
    val centerY = transform.offsetY + (safe.y + safe.height / 2f) * transform.scale
    return ScreenPreviewGeometry(centerX - width / 2f, centerY - height / 2f, width, height)
}

private fun intersects(
    a: ScreenPreviewGeometry,
    b: ScreenPreviewGeometry,
): Boolean =
    a.x < b.x + b.width &&
        a.x + a.width > b.x &&
        a.y < b.y + b.height &&
        a.y + a.height > b.y

private fun containsRect(
    outer: ScreenPreviewGeometry,
    inner: ScreenPreviewGeometry,
    tolerance: Float = 1f,
): Boolean =
    outer.x - tolerance <= inner.x &&
        outer.y - tolerance <= inner.y &&
        outer.x + outer.width + tolerance >= inner.x + inner.width &&
        outer.y + outer.height + tolerance >= inner.y + inner.height

private fun intersection(
    a: ScreenPreviewGeometry,
    b: ScreenPreviewGeometry,
): ScreenPreviewGeometry {
    val left = max(a.x, b.x)
    val top = max(a.y, b.y)
    val right = min(a.x + a.width, b.x + b.width)
    val bottom = min(a.y + a.height, b.y + b.height)
    return ScreenPreviewGeometry(left, top, right - left, bottom - top)
}

/** Pure, deterministic layout calculation used by the Canvas and JVM tests. */
fun screenPreviewLayout(
    document: ScreenPreviewDocument,
    canvasWidth: Float,
    canvasHeight: Float,
): ScreenPreviewLayout {
    val safeWidth = canvasWidth.takeIf { it.isFinite() && it > 0f } ?: 0f
    val safeHeight = canvasHeight.takeIf { it.isFinite() && it > 0f } ?: 0f
    val transform =
        scaleEnvironment(
            document.environment.width,
            document.environment.height,
            safeWidth,
            safeHeight,
        )
    val viewportWidth =
        (document.environment.width * transform.scale).takeIf { it.isFinite() && it > 0f } ?: 0f
    val viewportHeight =
        (document.environment.height * transform.scale).takeIf { it.isFinite() && it > 0f } ?: 0f
    val offset = Offset(transform.offsetX, transform.offsetY)
    val viewport = ScreenPreviewGeometry(offset.x, offset.y, viewportWidth, viewportHeight)
    val placements =
        document.elements.map { element ->
            ScreenPreviewPlacement(
                element.role.lowercase(),
                safeGeometry(element.geometry),
                mapGeometry(element.geometry, transform),
            )
        }
    val bands =
        placements.filter { it.role in bandRoles }.map { placement ->
            val sourceHeight = placement.source.height * transform.scale
            val height =
                sourceHeight.takeIf { it.isFinite() && it > 0f } ?: if (placement.role == "sys") {
                    SYSTEM_BAND * transform.scale
                } else {
                    IME_BAND * transform.scale
                }
            ScreenPreviewBand(
                role = placement.role,
                canvas =
                    placement.canvas.copy(
                        x = viewport.x,
                        y =
                            if (placement.role == "sys") {
                                viewport.y
                            } else {
                                viewport.y + viewport.height - min(height, viewport.height)
                            },
                        width = viewport.width,
                        height = min(height, viewport.height),
                    ),
            )
        }
    val gaps =
        document.gaps
            .map { mapGeometry(it, transform) }
            .filter { it.isDrawable() }
            .take(MAX_GAPS)
    val contentPlacements = placements.filter { it.role !in bandRoles }
    val overlapHalos =
        contentPlacements
            .flatMapIndexed { index, first ->
                contentPlacements.drop(index + 1).mapNotNull { second ->
                    val partialOverlap =
                        intersects(first.canvas, second.canvas) &&
                            !containsRect(first.canvas, second.canvas) &&
                            !containsRect(second.canvas, first.canvas)
                    intersection(first.canvas, second.canvas).takeIf { partialOverlap }
                }
            }.distinct()
            .take(MAX_ELEMENTS)
    return ScreenPreviewLayout(transform.scale, offset, viewport, placements, bands, gaps, overlapHalos)
}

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

private fun DrawScope.drawRole(
    element: ScreenPreviewPlacement,
    colors: ColorScheme,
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
            hatch(element.canvas, outline)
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
            drawRoundRect(outline, rect.topLeft, rect.size, CornerRadius(rect.height / 2f, rect.height / 2f))
            drawCircle(fill, max(1f, rect.height / 2f - 2f), Offset(rect.right - rect.height / 2f, rect.center.y))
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
}

private fun DrawScope.drawGap(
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

/** Compose renderer. It draws only structural geometry; captured text is never rendered or stored. */
@Composable
fun ScreenPreviewCanvas(
    snapshot: JsonObject,
    modifier: Modifier = Modifier,
    background: Color = MaterialTheme.colorScheme.background,
) {
    val colors = MaterialTheme.colorScheme
    val document = parseScreenPreview(snapshot)
    Canvas(
        modifier =
            modifier.semantics {
                contentDescription = screenPreviewBoundaryDescriptions(document).joinToString(". ")
            },
    ) {
        drawRect(background)
        val layout = screenPreviewLayout(document, size.width, size.height)
        if (layout.scale <= 0f) return@Canvas
        layout.overlapHalos.forEach { halo ->
            drawRect(
                colors.tertiary.copy(alpha = 0.8f),
                Offset(halo.x - 2f, halo.y - 2f),
                androidx.compose.ui.geometry
                    .Size(halo.width + 4f, halo.height + 4f),
                style = Stroke(2f),
            )
        }
        layout.bands.forEach { band ->
            val color =
                if (band.role == "ime") {
                    colors.surfaceVariant
                } else {
                    colors.outlineVariant
                }
            drawRect(
                color,
                Offset(band.canvas.x, band.canvas.y),
                androidx.compose.ui.geometry
                    .Size(band.canvas.width, band.canvas.height),
            )
        }
        layout.elements.filter { it.role !in bandRoles }.forEach { drawRole(it, colors) }
        layout.gaps.forEach { drawGap(it, colors) }
    }
}

/** Convenience overload for callers that have already decoded the envelope. */
@Composable
fun ScreenPreviewCanvas(
    document: ScreenPreviewDocument,
    modifier: Modifier = Modifier,
    background: Color = MaterialTheme.colorScheme.background,
) {
    val colors = MaterialTheme.colorScheme
    Canvas(
        modifier =
            modifier.semantics {
                contentDescription = screenPreviewBoundaryDescriptions(document).joinToString(". ")
            },
    ) {
        drawRect(background)
        val layout = screenPreviewLayout(document, size.width, size.height)
        if (layout.scale <= 0f) return@Canvas
        layout.overlapHalos.forEach { halo ->
            drawRect(
                colors.tertiary.copy(alpha = 0.8f),
                Offset(halo.x - 2f, halo.y - 2f),
                androidx.compose.ui.geometry
                    .Size(halo.width + 4f, halo.height + 4f),
                style = Stroke(2f),
            )
        }
        layout.bands.forEach { band ->
            val color =
                if (band.role == "ime") {
                    colors.surfaceVariant
                } else {
                    colors.outlineVariant
                }
            drawRect(
                color,
                Offset(band.canvas.x, band.canvas.y),
                androidx.compose.ui.geometry
                    .Size(band.canvas.width, band.canvas.height),
            )
        }
        layout.elements.filter { it.role !in bandRoles }.forEach { drawRole(it, colors) }
        layout.gaps.forEach { drawGap(it, colors) }
    }
}
