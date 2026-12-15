@file:Suppress(
    "PackageNaming",
    "ktlint:standard:package-name",
    "TooManyFunctions",
    "LongMethod",
    "CyclomaticComplexMethod",
)

package pd.screen_snapshot.v1

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.graphics.Rect as AndroidRect

/** Stable wire schema for accessibility-derived screen snapshots. */
const val SCHEMA: String = "pd.screen_snapshot.v1"

/** Hard limits applied while copying an Android accessibility tree. */
const val MAX_RAW_VISIT: Int = 1_500
const val MAX_DEPTH: Int = 28
const val MAX_NODES: Int = 350
const val MAX_TEXT: Int = 500
const val MAX_DESCRIPTION: Int = 160
const val MAX_HINT: Int = 160
const val MAX_ERROR: Int = 160

/** A device-independent rectangle used by the pure pruning and hashing stages. */
data class Rect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Long get() = width.toLong() * height.toLong()

    fun contains(other: Rect): Boolean =
        left <= other.left &&
            top <= other.top &&
            right >= other.right &&
            bottom >= other.bottom

    companion object {
        val EMPTY = Rect(0, 0, 0, 0)

        fun fromAndroid(rect: AndroidRect): Rect = Rect(rect.left, rect.top, rect.right, rect.bottom)
    }
}

/** Bit flags carried by a raw node. Values are part of the v1 schema. */
object FLAGS {
    const val PW: Int = 1 shl 7
    const val CL: Int = 1 shl 10
}

/** Window types represented in the v1 wire schema. */
object TYPES {
    const val APP: String = "app"
    const val IME: String = "ime"
    const val SYS: String = "sys"
}

/** Immutable node copied from AccessibilityNodeInfo before any pruning occurs. */
data class RawNode(
    val bounds: Rect,
    val className: String? = null,
    val packageName: String? = null,
    val text: String? = null,
    val contentDesc: String? = null,
    val hint: String? = null,
    val error: String? = null,
    val resourceId: String? = null,
    val flags: Int = 0,
    val inputType: Int = 0,
    val drawingOrder: Int = 0,
    val visibleToUser: Boolean = true,
    val children: List<RawNode> = emptyList(),
    /** Optional effective clip supplied by a platform adapter or a fixture. */
    val clipBounds: Rect? = null,
    /** Conservative clipping/visibility marker; bit 10 is the compact-layout flag. */
    val cl: Int = 0,
) {
    init {
        require(children.none { it === this }) { "RawNode cannot contain itself" }
    }
}

/** Immutable accessibility window. System and IME windows deliberately have no root. */
data class RawWindow(
    val t: String,
    val l: Int,
    val b: Rect,
    val root: RawNode? = null,
)

/** Complete pre-pruning input. Later stages may replace [windows] with a pruned tree. */
data class ScreenSnapshot(
    val schema: String = SCHEMA,
    val windows: List<RawWindow> = emptyList(),
)

/** Inputs that affect only bounded copying; it intentionally contains no app policy. */
data class CaptureEnv(
    val activeWindowId: Int? = null,
    val maxRawVisit: Int = MAX_RAW_VISIT,
    val maxDepth: Int = MAX_DEPTH,
    val maxNodes: Int = MAX_NODES,
) {
    init {
        require(maxRawVisit > 0) { "maxRawVisit must be positive" }
        require(maxDepth >= 0) { "maxDepth must not be negative" }
        require(maxNodes > 0) { "maxNodes must be positive" }
    }
}

/** Capture-facing result; serialization and hashing are intentionally later-stage concerns. */
data class CaptureBundle(
    val screenText: String,
    val snapshot: ScreenSnapshot? = null,
    val contentHash: String? = null,
)

/** Compatibility names for callers that use the wire vocabulary. */
typealias Window = RawWindow
typealias Environment = CaptureEnv

/**
 * Copies only bounded, immutable data from Android's live accessibility objects.
 *
 * IME and system windows are metadata-only by design. The active application root is
 * copied once; no node is recycled because AccessibilityNodeInfo recycling is a no-op on
 * the supported API range (33+).
 */
fun fromAccessibility(
    windows: List<AccessibilityWindowInfo>,
    activeRoot: AccessibilityNodeInfo?,
    env: CaptureEnv = CaptureEnv(),
): List<RawWindow> {
    val state = CopyState(env)
    return windows.mapIndexedNotNull { index, window ->
        val bounds = AndroidRect()
        window.getBoundsInScreen(bounds)
        val type =
            when (window.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> TYPES.IME
                AccessibilityWindowInfo.TYPE_SYSTEM -> TYPES.SYS
                else -> TYPES.APP
            }
        val metadataOnly = type == TYPES.IME || type == TYPES.SYS
        val root =
            if (metadataOnly || state.rootCopied || activeRoot == null || !isActive(window, env)) {
                null
            } else {
                state.rootCopied = true
                copyNode(activeRoot, 0, state)
            }
        RawWindow(type, index, Rect.fromAndroid(bounds), root)
    }
}

private fun isActive(
    window: AccessibilityWindowInfo,
    env: CaptureEnv,
): Boolean = env.activeWindowId?.let { window.id == it } ?: window.isActive

private class CopyState(
    private val env: CaptureEnv,
) {
    var visits: Int = 0
    var nodes: Int = 0
    var rootCopied: Boolean = false
    val maxRawVisit get() = env.maxRawVisit
    val maxDepth get() = env.maxDepth
    val maxNodes get() = env.maxNodes
}

private fun copyNode(
    node: AccessibilityNodeInfo,
    depth: Int,
    state: CopyState,
): RawNode? {
    if (depth > state.maxDepth || state.visits >= state.maxRawVisit || state.nodes >= state.maxNodes) return null
    state.visits++
    state.nodes++

    val bounds = AndroidRect()
    node.getBoundsInScreen(bounds)
    val password = isPassword(node)
    val flags = if (password) FLAGS.PW else 0
    val text = safeText(node.text, MAX_TEXT, password)
    val contentDesc = safeText(node.contentDescription, MAX_DESCRIPTION, password)
    val hint = safeText(node.hintText, MAX_HINT, password)
    val error = safeText(node.error, MAX_ERROR, password)

    val children =
        buildList {
            val indexed =
                (0 until node.childCount).mapNotNull { index ->
                    if (state.visits >= state.maxRawVisit || state.nodes >= state.maxNodes) return@mapNotNull null
                    runCatching { node.getChild(index) }.getOrNull()?.let { index to it }
                }
            val ordered =
                if (indexed.any { it.second.drawingOrder != 0 }) {
                    indexed.sortedWith(compareBy({ it.second.drawingOrder }, { it.first }))
                } else {
                    indexed
                }
            ordered.forEach { (_, child) ->
                copyNode(child, depth + 1, state)?.let(::add)
            }
        }
    return RawNode(
        bounds = Rect.fromAndroid(bounds),
        className = node.className?.toString(),
        packageName = node.packageName?.toString(),
        text = text,
        contentDesc = contentDesc,
        hint = hint,
        error = error,
        resourceId = node.viewIdResourceName,
        flags = flags,
        inputType = node.inputType,
        drawingOrder = node.drawingOrder,
        visibleToUser = node.isVisibleToUser,
        children = children,
    )
}

private fun safeText(
    value: CharSequence?,
    limit: Int,
    password: Boolean,
): String? {
    val text = value?.toString()?.takeIf { it.isNotEmpty() } ?: return null
    if (password) return "•".repeat(minOf(text.length, 24))
    return if (text.length <= limit) text else text.substring(0, limit)
}

private fun isPassword(node: AccessibilityNodeInfo): Boolean {
    if (node.isPassword) return true
    return when (node.inputType) {
        0x80, 0xE0, 0x90, 0x10 -> true
        else -> false
    }
}

/**
 * Applies the wire-format pruning pipeline.  This is deliberately a pure operation: callers
 * may retain the bounded raw copy for diagnostics without allowing it into the payload.
 */
fun pruneSnapshot(
    snapshot: ScreenSnapshot,
    dp: Float = 1f,
): ScreenSnapshot {
    val windows =
        snapshot.windows.map { window ->
            val root = window.root ?: return@map window
            val unwrapped = unwrapWindowRoot(root, window.b, dp)
            val kept = pruneNode(unwrapped, window.b, dp, 0)
            window.copy(root = kept.firstOrNull())
        }
    return snapshot.copy(windows = windows)
}

/** Alias used by capture code that treats pruning as extraction's final phase. */
fun extractSnapshot(
    snapshot: ScreenSnapshot,
    dp: Float = 1f,
): ScreenSnapshot = pruneSnapshot(snapshot, dp)

private fun pruneNode(
    node: RawNode,
    windowBounds: Rect,
    dp: Float,
    depth: Int,
    parentClip: Rect? = null,
): List<RawNode> {
    if (!node.visibleToUser || node.bounds.area <= 0L) return emptyList()
    val clip = node.clipBounds ?: parentClip
    if (clip != null && !intersects(node.bounds, clip)) return emptyList()

    val children =
        orderedChildren(node.children)
            .flatMap { pruneNode(it, windowBounds, dp, depth + 1, clip) }
            .let { mergeRoleShadows(it) }
    val marked =
        node.copy(
            cl = node.cl or compactLayout(node, windowBounds, dp),
            children = children,
        )
    if (isEmptyNonSemantic(marked)) return children
    if (isPassThrough(marked, dp)) return children
    return listOf(marked)
}

private fun orderedChildren(children: List<RawNode>): List<RawNode> {
    if (children.isEmpty()) return children
    if (children.any { it.drawingOrder != 0 }) {
        return children
            .withIndex()
            .sortedWith(compareBy<IndexedValue<RawNode>> { it.value.drawingOrder }.thenBy { it.index })
            .map { it.value }
    }
    val chromeFirst =
        children.withIndex().sortedWith(
            compareBy<IndexedValue<RawNode>> { chromePriority(it.value) }
                .thenComparator { a, b ->
                    if (a.value.drawingOrder != 0 || b.value.drawingOrder != 0) {
                        compareValuesBy(a, b, { it.value.drawingOrder }, { it.index })
                    } else {
                        a.index.compareTo(b.index)
                    }
                },
        )
    return chromeFirst.map { it.value }
}

private fun chromePriority(node: RawNode): Int {
    val value = "${node.packageName.orEmpty()} ${node.className.orEmpty()}".lowercase()
    return when {
        "chrome" in value -> 0
        isContentRole(node) -> 2
        else -> 1
    }
}

private fun mergeRoleShadows(nodes: List<RawNode>): List<RawNode> {
    if (nodes.size < 2) return nodes
    return nodes.filterIndexed { index, candidate ->
        if (!isComposeRoleShadow(candidate)) return@filterIndexed true
        val sibling = nodes.firstOrNull { it !== candidate && it.bounds == candidate.bounds }
        sibling == null || candidate.text.isNullOrEmpty() || candidate.text == sibling.text
    }
}

private fun isComposeRoleShadow(node: RawNode): Boolean {
    val value = "${node.className.orEmpty()} ${node.resourceId.orEmpty()}".lowercase()
    val role = listOf("btn", "fab", "chk", "sw", "rad").any { value.contains(it) }
    val shadow = value.contains("shadow") || value.contains("compose")
    return role && shadow
}

private fun isEmptyNonSemantic(node: RawNode): Boolean {
    if (node.text != null || node.contentDesc != null || node.hint != null || node.error != null) return false
    if (node.children.any(::isEditNode)) return false
    val value = node.className.orEmpty().lowercase()
    if ("divider" in value || "separator" in value) return false
    return isBox(node)
}

private fun isPassThrough(
    node: RawNode,
    dp: Float,
): Boolean {
    if (node.children.size != 1 || !isBox(node)) return false
    val child = node.children.single()
    val web = isWebNode(node) || isWebNode(child)
    val tolerance = if (web) kotlin.math.ceil(dp.toDouble()).toInt() else 0
    return closeBounds(node.bounds, child.bounds, tolerance)
}

private fun isBox(node: RawNode): Boolean {
    val value = node.className.orEmpty().lowercase()
    return value.isEmpty() ||
        value.endsWith("view") ||
        value.contains("layout") ||
        value.contains("box") ||
        value.contains("group") ||
        value.contains("container") ||
        value.contains("compose")
}

private fun isEditNode(node: RawNode): Boolean {
    val value = node.className.orEmpty().lowercase()
    return value.contains("edittext") || value.contains("textfield") || value.contains("editor")
}

private fun isWebNode(node: RawNode): Boolean =
    node.className
        .orEmpty()
        .lowercase()
        .contains("webview") ||
        node.packageName
            .orEmpty()
            .lowercase()
            .contains("web")

private fun isContentRole(node: RawNode): Boolean {
    val value = node.className.orEmpty().lowercase()
    return value.contains("scr") || value.contains("list") || value.contains("webview")
}

private fun unwrapWindowRoot(
    root: RawNode,
    window: Rect,
    dp: Float,
): RawNode {
    if (root.bounds != window || root.children.size != 1) return root
    val child = root.children.single()
    return if (isContentRole(child)) child else root
}

private fun compactLayout(
    node: RawNode,
    window: Rect,
    dp: Float,
): Int {
    val visibilityDiffers = node.clipBounds != null && node.clipBounds != node.bounds
    val childNearEdge =
        node.children.any { child ->
            if (!isContentRole(child)) return@any false
            val inset =
                minOf(
                    child.bounds.left - window.left,
                    child.bounds.top - window.top,
                    window.right - child.bounds.right,
                    window.bottom - child.bounds.bottom,
                )
            val nearEdge =
                listOf(
                    child.bounds.left - window.left,
                    child.bounds.top - window.top,
                    window.right - child.bounds.right,
                    window.bottom - child.bounds.bottom,
                ).any { kotlin.math.abs(it.toFloat()) <= 1.5f }
            nearEdge && inset < 7.5f * dp
        }
    return if (!node.visibleToUser || visibilityDiffers || childNearEdge) FLAGS.CL else 0
}

private fun intersects(
    a: Rect,
    b: Rect,
): Boolean = a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top

private fun closeBounds(
    a: Rect,
    b: Rect,
    tolerance: Int,
): Boolean =
    kotlin.math.abs(a.left - b.left) <= tolerance &&
        kotlin.math.abs(a.top - b.top) <= tolerance &&
        kotlin.math.abs(a.right - b.right) <= tolerance &&
        kotlin.math.abs(a.bottom - b.bottom) <= tolerance

/** Stable, allocation-light canonical JSON for pd.screen_snapshot.v1. */
fun ScreenSnapshot.toCanonicalJson(): String {
    val out = StringBuilder()
    out.append('{').field("schema", schema).append(",\"windows\":[")
    windows.forEachIndexed { index, window ->
        if (index > 0) out.append(',')
        out
            .append('{')
            .field("t", window.t)
            .append(",\"l\":")
            .append(window.l)
            .append(",\"b\":")
            .rect(window.b)
            .append(",\"root\":")
        if (window.root == null) out.append("null") else out.node(window.root)
        out.append('}')
    }
    return out.append("]}").toString()
}

fun canonicalJson(snapshot: ScreenSnapshot): String = snapshot.toCanonicalJson()

private fun StringBuilder.node(node: RawNode) {
    append('{').append("\"b\":").rect(node.bounds)
    fieldNullable("class", node.className)
    fieldNullable("pkg", node.packageName)
    fieldNullable("text", node.text)
    fieldNullable("desc", node.contentDesc)
    fieldNullable("hint", node.hint)
    fieldNullable("err", node.error)
    fieldNullable("res", node.resourceId)
    append(",\"f\":").append(node.flags).append(",\"cl\":").append(node.cl)
    append(",\"children\":[")
    node.children.forEachIndexed { index, child ->
        if (index > 0) append(',')
        node(child)
    }
    append("]}")
}

private fun StringBuilder.rect(rect: Rect): StringBuilder =
    append('{')
        .append("\"l\":")
        .append(rect.left)
        .append(",\"t\":")
        .append(rect.top)
        .append(",\"r\":")
        .append(rect.right)
        .append(",\"b\":")
        .append(rect.bottom)
        .append('}')

private fun StringBuilder.field(
    name: String,
    value: String,
): StringBuilder = append('"').append(name).append("\":").quoted(value)

private fun StringBuilder.fieldNullable(
    name: String,
    value: String?,
): StringBuilder {
    append(",\"'").delete(length - 1, length)
    append(name).append("\":")
    return if (value == null) append("null") else quoted(value)
}

private fun StringBuilder.quoted(value: String): StringBuilder {
    append('"')
    value.forEach { ch ->
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> {
                if (ch.code < 0x20) {
                    append("\\u%04x".format(ch.code))
                } else {
                    append(ch)
                }
            }
        }
    }
    return append('"')
}
