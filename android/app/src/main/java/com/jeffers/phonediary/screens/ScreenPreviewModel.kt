@file:Suppress("TooManyFunctions")

package com.jeffers.phonediary.screens

import com.jeffers.phonediary.R
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.min

internal const val MAX_ELEMENTS = 512
internal const val MAX_GAPS = 8
private const val DEFAULT_WIDTH = 360f
private const val DEFAULT_HEIGHT = 720f
private val safeWindowTags = setOf("main", "app", "sys", "ime", "overlay", "dialog")
internal const val SYSTEM_BAND = 24f
internal const val IME_BAND = 240f

data class ScaleTransform(
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
) {
    val isDrawable: Boolean get() = scale > 0f
}

/** Pure, defensive aspect-preserving transform for the source environment. */
fun scaleEnvironment(
    environmentWidth: Float,
    environmentHeight: Float,
    canvasWidth: Float,
    canvasHeight: Float,
): ScaleTransform {
    val valid = { value: Float -> value.isFinite() && value > 0f }
    if (!valid(environmentWidth) ||
        !valid(environmentHeight) ||
        !valid(canvasWidth) ||
        !valid(canvasHeight)
    ) {
        return ScaleTransform(0f, 0f, 0f)
    }
    val scale = min(canvasWidth / environmentWidth, canvasHeight / environmentHeight)
    if (!valid(scale)) return ScaleTransform(0f, 0f, 0f)
    return ScaleTransform(
        scale = scale,
        offsetX = (canvasWidth - environmentWidth * scale) / 2f,
        offsetY = (canvasHeight - environmentHeight * scale) / 2f,
    )
}

internal fun safeGeometry(geometry: ScreenPreviewGeometry): ScreenPreviewGeometry =
    geometry.takeIf {
        it.x.isFinite() &&
            it.y.isFinite() &&
            it.width.isFinite() &&
            it.height.isFinite() &&
            it.width > 0f &&
            it.height > 0f
    } ?: ScreenPreviewGeometry(0f, 0f, 0f, 0f)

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
    val windowTag: String = "main",
    val text: String? = null,
)

data class ScreenPreviewDocument(
    val environment: ScreenPreviewEnvironment,
    val elements: List<ScreenPreviewElement>,
    val gaps: List<ScreenPreviewGeometry> = emptyList(),
)

enum class ScreenPreviewRoleKind(
    val labelRes: Int,
) {
    SYSTEM_WINDOW(R.string.screen_preview_role_system_window),
    KEYBOARD_WINDOW(R.string.screen_preview_role_keyboard_window),
    TEXT(R.string.screen_preview_role_text),
    BUTTON(R.string.screen_preview_role_button),
    TEXT_ENTRY(R.string.screen_preview_role_text_entry),
    MEDIA(R.string.screen_preview_role_media),
    WINDOW(R.string.screen_preview_role_window),
}

data class ScreenPreviewBoundsValues(
    val left: String,
    val top: String,
    val width: String,
    val height: String,
)

sealed interface ScreenPreviewNodeDescription {
    data class Boundary(
        val index: Int,
        val role: ScreenPreviewRoleKind,
        val text: String?,
        val bounds: ScreenPreviewBoundsValues,
        val windowTag: String,
    ) : ScreenPreviewNodeDescription

    data class UnmappedArea(
        val index: Int,
        val bounds: ScreenPreviewBoundsValues,
    ) : ScreenPreviewNodeDescription
}

fun screenPreviewRoleKind(role: String): ScreenPreviewRoleKind =
    when (role.lowercase()) {
        "sys" -> ScreenPreviewRoleKind.SYSTEM_WINDOW
        "ime" -> ScreenPreviewRoleKind.KEYBOARD_WINDOW
        "txt" -> ScreenPreviewRoleKind.TEXT
        "btn" -> ScreenPreviewRoleKind.BUTTON
        "edit" -> ScreenPreviewRoleKind.TEXT_ENTRY
        "img", "surf", "vid", "web" -> ScreenPreviewRoleKind.MEDIA
        else -> ScreenPreviewRoleKind.WINDOW
    }

/**
 * Structured TalkBack description data for the screen preview so pure JVM tests can verify
 * boundary metadata while Compose UI resolves localized labels from Android string resources.
 */
fun screenPreviewNodeDescriptions(document: ScreenPreviewDocument): List<ScreenPreviewNodeDescription> =
    buildList {
        document.elements.forEachIndexed { index, element ->
            add(
                ScreenPreviewNodeDescription.Boundary(
                    index = index + 1,
                    role = screenPreviewRoleKind(element.role),
                    text = element.text?.takeIf { it.isNotBlank() },
                    bounds = element.geometry.toBoundsValues(),
                    windowTag = element.windowTag,
                ),
            )
        }
        document.gaps.forEachIndexed { index, gap ->
            add(
                ScreenPreviewNodeDescription.UnmappedArea(
                    index = index + 1,
                    bounds = gap.toBoundsValues(),
                ),
            )
        }
    }

/**
 * TalkBack labels for the screen preview, including captured unredacted node text when present.
 */
fun screenPreviewBoundaryDescriptions(document: ScreenPreviewDocument): List<String> =
    screenPreviewNodeDescriptions(document).map { node ->
        when (node) {
            is ScreenPreviewNodeDescription.Boundary -> {
                val labelPart = if (node.text.isNullOrBlank()) "" else ", ${node.text}"
                "Boundary ${node.index}: ${screenPreviewRoleLabel(node.role)}$labelPart, " +
                    "${screenPreviewBoundsLabel(node.bounds)}, window ${node.windowTag}"
            }
            is ScreenPreviewNodeDescription.UnmappedArea ->
                "Unmapped area ${node.index}, ${screenPreviewBoundsLabel(node.bounds)}"
        }
    }

private fun ScreenPreviewGeometry.toBoundsValues(): ScreenPreviewBoundsValues =
    ScreenPreviewBoundsValues(
        left = x.display(),
        top = y.display(),
        width = width.display(),
        height = height.display(),
    )

private fun screenPreviewBoundsLabel(bounds: ScreenPreviewBoundsValues): String =
    "bounds left ${bounds.left}, top ${bounds.top}, width ${bounds.width}, height ${bounds.height}"

private fun Float.display(): String =
    when {
        this % 1f == 0f -> toInt().toString()
        else -> "%.1f".format(java.util.Locale.US, this)
    }

private fun screenPreviewRoleLabel(role: ScreenPreviewRoleKind): String =
    when (role) {
        ScreenPreviewRoleKind.SYSTEM_WINDOW -> "system window"
        ScreenPreviewRoleKind.KEYBOARD_WINDOW -> "keyboard window"
        ScreenPreviewRoleKind.TEXT -> "text boundary"
        ScreenPreviewRoleKind.BUTTON -> "button boundary"
        ScreenPreviewRoleKind.TEXT_ENTRY -> "text-entry boundary"
        ScreenPreviewRoleKind.MEDIA -> "media boundary"
        ScreenPreviewRoleKind.WINDOW -> "window boundary"
    }

data class ScreenPreviewPlacement(
    val role: String,
    val source: ScreenPreviewGeometry,
    val canvas: ScreenPreviewGeometry,
    val text: String? = null,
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

/**
 * The payload exactly as received, pretty-printed for a narrow screen. Only whitespace
 * changes: every key, its order and every value are the ones the RPC returned, so a reader
 * comparing this with the parent's portal sees the same object.
 */
private val verbatimJson = Json { prettyPrint = true }

fun JsonObject.verbatimJson(): String = verbatimJson.encodeToString(JsonObject.serializer(), this)

private fun JsonElement?.number(default: Float = 0f): Float {
    val value = (this as? JsonPrimitive)?.doubleOrNull?.toFloat() ?: return default
    return value.takeIf { it.isFinite() } ?: default
}

private fun JsonElement?.text(default: String = ""): String = (this as? JsonPrimitive)?.contentOrNull ?: default

private fun JsonElement?.objectOrNull(): JsonObject? = this as? JsonObject

private fun JsonElement?.arrayOrEmpty(): JsonArray = this as? JsonArray ?: JsonArray(emptyList())

private fun geometryOf(node: JsonObject): ScreenPreviewGeometry? {
    val source = node.value("bounds", "rect", "geometry", "b").objectOrNull() ?: node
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
    val windows = snapshot["windows"].arrayOrEmpty().orEmptyObjects()
    val windowBounds = windows.mapNotNull(::geometryOf)
    val inferredWidth = windowBounds.maxOfOrNull { it.x + it.width } ?: DEFAULT_WIDTH
    val inferredHeight = windowBounds.maxOfOrNull { it.y + it.height } ?: DEFAULT_HEIGHT
    val width = source.value("w", "width", "screen_width_px").number(inferredWidth)
    val height = source.value("h", "height", "screen_height_px").number(inferredHeight)
    return ScreenPreviewEnvironment(
        width = width.takeIf { it > 0f } ?: DEFAULT_WIDTH,
        height = height.takeIf { it > 0f } ?: DEFAULT_HEIGHT,
    )
}

private fun JsonArray.orEmptyObjects(): List<JsonObject> = mapNotNull { it as? JsonObject }

private fun flattenNodes(
    node: JsonObject,
    into: MutableList<Pair<JsonObject, String>>,
    windowTag: String,
) {
    into += node to windowTag
    (node["children"] as? JsonArray)?.forEach { child ->
        (child as? JsonObject)?.let { flattenNodes(it, into, windowTag) }
    }
}

private fun canonicalNodes(snapshot: JsonObject): List<Pair<JsonObject, String>> {
    val windows = snapshot["windows"].arrayOrEmpty().orEmptyObjects()
    if (windows.isEmpty()) {
        return snapshot
            .value("nodes", "elements", "layout", "children")
            .arrayOrEmpty()
            .mapNotNull { it as? JsonObject }
            .map { it to windowTagForNode(it) }
    }
    return buildList {
        windows.forEach { window ->
            val type =
                window["t"]
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.lowercase()
                    .orEmpty()
            val windowTag =
                safeWindowTag(window.value("tag", "window_tag", "id", "t").text("main"))
            val root = window["root"] as? JsonObject
            if (root != null) {
                flattenNodes(root, this, windowTag)
            } else if (type == "sys" || type == "ime") {
                window["b"]?.let { bounds ->
                    add(JsonObject(mapOf("role" to JsonPrimitive(type), "b" to bounds)) to windowTag)
                }
            }
        }
    }
}

private fun windowTagForNode(node: JsonObject): String =
    safeWindowTag(
        node
            .value("window", "window_tag", "windowTag", "tag", "t")
            .text("main"),
    )

private fun safeWindowTag(tag: String): String =
    when {
        tag.lowercase() in safeWindowTags -> tag.lowercase()
        else -> "window"
    }

private fun roleForNode(node: JsonObject): String {
    val explicit =
        node
            .value("role", "type", "kind", "c")
            .text()
            .trim()
            .lowercase()
    if (explicit.isNotEmpty()) return explicit
    val className = node.value("class", "className").text().lowercase()
    return when {
        "webview" in className -> "web"
        "floatingactionbutton" in className -> "fab"
        "button" in className -> "btn"
        "edittext" in className || "textfield" in className -> "edit"
        "checkbox" in className -> "chk"
        "switch" in className -> "sw"
        "radiobutton" in className -> "rad"
        "seekbar" in className -> "rng"
        "imageview" in className -> "img"
        "textview" in className -> "txt"
        else -> "box".takeIf { className.isNotEmpty() }.orEmpty()
    }
}

/** Decode the canonical v1 window tree or the compact test form, retaining unredacted text. */
fun parseScreenPreview(snapshot: JsonObject): ScreenPreviewDocument {
    val environment = parseEnvironment(snapshot)
    val parsed =
        canonicalNodes(snapshot)
            .mapNotNull { (item, windowTag) ->
                val node = item
                val role =
                    roleForNode(node).ifEmpty {
                        if (node["gap"]?.jsonPrimitive?.booleanOrNull == true) "gap" else ""
                    }
                val geometry =
                    geometryOf(node) ?: when (role) {
                        "sys" -> ScreenPreviewGeometry(0f, 0f, environment.width, SYSTEM_BAND)
                        "ime" -> ScreenPreviewGeometry(0f, environment.height - IME_BAND, environment.width, IME_BAND)
                        else -> null
                    }
                val direct =
                    node
                        .value(
                            "text",
                            "t",
                            "label",
                            "value",
                            "content",
                            "desc",
                            "d",
                            "contentDescription",
                            "hint",
                            "err",
                            "error",
                        ).text()
                        .trim()
                val fallbackHint =
                    node["h"]
                        .text()
                        .trim()
                        .takeIf { it.isNotEmpty() && it.toFloatOrNull() == null }
                val text = direct.takeIf { it.isNotEmpty() } ?: fallbackHint
                role.takeIf { it.isNotEmpty() }?.let { roleName ->
                    geometry?.let { ScreenPreviewElement(roleName, it, windowTag, text) }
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
