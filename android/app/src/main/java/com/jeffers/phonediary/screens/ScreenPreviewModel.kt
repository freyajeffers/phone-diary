package com.jeffers.phonediary.screens

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

internal const val MAX_ELEMENTS = 512
internal const val MAX_GAPS = 64
private const val DEFAULT_WIDTH = 360f
private const val DEFAULT_HEIGHT = 720f
internal const val SYSTEM_BAND = 24f
internal const val IME_BAND = 240f

data class ScreenPreviewEnvironment(
    val width: Float,
    val height: Float,
)

data class ScreenPreviewGeometry(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
) {
    fun isDrawable(): Boolean =
        width > 0f &&
            height > 0f &&
            x.isFinite() &&
            y.isFinite() &&
            width.isFinite() &&
            height.isFinite()
}

data class ScreenPreviewElement(
    val role: String,
    val geometry: ScreenPreviewGeometry,
)

data class ScreenPreviewDocument(
    val environment: ScreenPreviewEnvironment,
    val elements: List<ScreenPreviewElement>,
    val gaps: List<ScreenPreviewGeometry> = emptyList(),
)

/**
 * TalkBack labels for the content-free schematic. Labels contain only role names and geometry
 * categories; captured text is never copied into the accessibility tree.
 */
fun screenPreviewBoundaryDescriptions(document: ScreenPreviewDocument): List<String> =
    buildList {
        document.elements.forEachIndexed { index, element ->
            add("Boundary ${index + 1}: ${screenPreviewRoleLabel(element.role)}")
        }
        document.gaps.forEachIndexed { index, _ -> add("Redacted area ${index + 1}") }
    }

private fun screenPreviewRoleLabel(role: String): String =
    when (role.lowercase()) {
        "sys" -> "system window"
        "ime" -> "keyboard window"
        "txt" -> "text boundary"
        "btn" -> "button boundary"
        "edit" -> "text-entry boundary"
        "img", "surf", "vid", "web" -> "redacted media boundary"
        else -> "window boundary"
    }

data class ScreenPreviewPlacement(
    val role: String,
    val source: ScreenPreviewGeometry,
    val canvas: ScreenPreviewGeometry,
)

data class ScreenPreviewBand(
    val role: String,
    val canvas: ScreenPreviewGeometry,
)

data class ScreenPreviewLayout(
    val scale: Float,
    val offset: androidx.compose.ui.geometry.Offset,
    val viewport: ScreenPreviewGeometry,
    val elements: List<ScreenPreviewPlacement>,
    val bands: List<ScreenPreviewBand>,
    val gaps: List<ScreenPreviewGeometry>,
    val overlapHalos: List<ScreenPreviewGeometry>,
)

private fun JsonObject.value(vararg names: String): JsonElement? = names.firstNotNullOfOrNull { this[it] }

private fun JsonElement?.number(default: Float = 0f): Float {
    val value = (this as? JsonPrimitive)?.doubleOrNull?.toFloat() ?: return default
    return value.takeIf { it.isFinite() } ?: default
}

private fun JsonElement?.text(default: String = ""): String = (this as? JsonPrimitive)?.contentOrNull ?: default

private fun JsonElement?.objectOrNull(): JsonObject? = this as? JsonObject

private fun JsonElement?.arrayOrEmpty(): JsonArray = this as? JsonArray ?: JsonArray(emptyList())

private fun geometryOf(node: JsonObject): ScreenPreviewGeometry? {
    val source = node.value("bounds", "rect", "geometry").objectOrNull() ?: node
    val x = source.value("x", "left", "l").number()
    val y = source.value("y", "top", "t").number()
    val right = source.value("right", "r").number(x)
    val bottom = source.value("bottom", "b").number(y)
    val widthValue = source.value("w", "width")
    val heightValue = source.value("h", "height")
    val width = widthValue?.number(right - x) ?: right - x
    val height = heightValue?.number(bottom - y) ?: bottom - y
    val result = ScreenPreviewGeometry(x, y, width, height)
    return result.takeIf { it.isDrawable() }
}

private fun parseEnvironment(snapshot: JsonObject): ScreenPreviewEnvironment {
    val source = snapshot.value("env", "environment", "display")?.objectOrNull() ?: snapshot
    val width = source.value("w", "width", "screen_width_px").number(DEFAULT_WIDTH)
    val height = source.value("h", "height", "screen_height_px").number(DEFAULT_HEIGHT)
    return ScreenPreviewEnvironment(
        width = width.takeIf { it > 0f } ?: DEFAULT_WIDTH,
        height = height.takeIf { it > 0f } ?: DEFAULT_HEIGHT,
    )
}

/** Decode only structural fields; text and other snapshot leaves are intentionally ignored. */
fun parseScreenPreview(snapshot: JsonObject): ScreenPreviewDocument {
    val environment = parseEnvironment(snapshot)
    val parsed =
        snapshot
            .value("nodes", "elements", "layout", "children")
            .arrayOrEmpty()
            .mapNotNull { item ->
                val node = item as? JsonObject ?: return@mapNotNull null
                val role =
                    node
                        .value("role", "type", "kind", "c")
                        .text()
                        .trim()
                        .lowercase()
                        .ifEmpty {
                            if (node["gap"]?.jsonPrimitive?.booleanOrNull == true) "gap" else ""
                        }
                val geometry =
                    geometryOf(node) ?: when (role) {
                        "sys" -> ScreenPreviewGeometry(0f, 0f, environment.width, SYSTEM_BAND)
                        "ime" -> ScreenPreviewGeometry(0f, environment.height - IME_BAND, environment.width, IME_BAND)
                        else -> null
                    }
                role.takeIf { it.isNotEmpty() }?.let { roleName ->
                    geometry?.let { ScreenPreviewElement(roleName, it) }
                }
            }.take(MAX_ELEMENTS)
    val elements = parsed.filterNot { it.role == "gap" || it.role == "gap_marker" }
    val gaps =
        snapshot
            .value("gaps", "geometry_gaps")
            .arrayOrEmpty()
            .mapNotNull { (it as? JsonObject)?.let(::geometryOf) }
            .plus(parsed.filter { it.role == "gap" || it.role == "gap_marker" }.map { it.geometry })
            .take(MAX_GAPS)
    return ScreenPreviewDocument(environment, elements, gaps)
}
