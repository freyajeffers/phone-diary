package com.jeffers.phonediary.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal val roleHatching = setOf("img", "surf", "vid", "web")
internal val bandRoles = setOf("sys", "ime")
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
                element.text,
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

/** Compose renderer drawing structural geometry and unredacted captured text labels. */
@Composable
fun ScreenPreviewCanvas(
    snapshot: JsonObject,
    modifier: Modifier = Modifier,
    background: Color = MaterialTheme.colorScheme.background,
) {
    ScreenPreviewCanvasContent(parseScreenPreview(snapshot), modifier, background)
}

/** Convenience overload for callers that have already decoded the envelope. */
@Composable
fun ScreenPreviewCanvas(
    document: ScreenPreviewDocument,
    modifier: Modifier = Modifier,
    background: Color = MaterialTheme.colorScheme.background,
) {
    ScreenPreviewCanvasContent(document, modifier, background)
}

@Composable
private fun ScreenPreviewCanvasContent(
    document: ScreenPreviewDocument,
    modifier: Modifier,
    background: Color,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier) {
        val canvasWidth = with(density) { maxWidth.toPx() }
        val canvasHeight = with(density) { maxHeight.toPx() }
        val layout = screenPreviewLayout(document, canvasWidth, canvasHeight)
        Box {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawPreview(layout, colors, background)
            }
            val descriptions = screenPreviewBoundaryDescriptions(document)
            layout.elements.forEachIndexed { index, placement ->
                if (placement.role !in bandRoles) {
                    ScreenPreviewSemanticsNode(
                        geometry = placement.canvas,
                        description = descriptions[index],
                        traversalOrder = index.toFloat(),
                        density = density,
                        text = placement.text,
                    )
                }
            }
            layout.gaps.forEachIndexed { index, gap ->
                ScreenPreviewSemanticsNode(
                    geometry = gap,
                    description = descriptions[document.elements.size + index],
                    traversalOrder = (document.elements.size + index).toFloat(),
                    density = density,
                )
            }
        }
    }
}

@Composable
private fun ScreenPreviewSemanticsNode(
    geometry: ScreenPreviewGeometry,
    description: String,
    traversalOrder: Float,
    density: androidx.compose.ui.unit.Density,
    text: String? = null,
) {
    if (!geometry.isDrawable()) return
    with(density) {
        Box(
            modifier =
                Modifier
                    .offset { IntOffset(geometry.x.roundToInt(), geometry.y.roundToInt()) }
                    .size(geometry.width.toDp(), geometry.height.toDp())
                    .semantics {
                        contentDescription = description
                        traversalIndex = traversalOrder
                    },
        ) {
            if (!text.isNullOrBlank()) {
                Text(
                    text = text,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPreview(
    layout: ScreenPreviewLayout,
    colors: ColorScheme,
    background: Color,
) {
    drawRect(background)
    if (layout.scale <= 0f) return
    layout.overlapHalos.forEach { halo ->
        drawRect(
            colors.tertiary.copy(alpha = 0.8f),
            Offset(halo.x - 2f, halo.y - 2f),
            Size(halo.width + 4f, halo.height + 4f),
            style = Stroke(2f),
        )
    }
    layout.bands.forEach { band ->
        val color = if (band.role == "ime") colors.surfaceVariant else colors.outlineVariant
        drawRect(color, Offset(band.canvas.x, band.canvas.y), Size(band.canvas.width, band.canvas.height))
    }
    layout.elements.filter { it.role !in bandRoles }.forEach { drawRole(it, colors) }
    layout.gaps.forEach { drawGap(it, colors) }
}
