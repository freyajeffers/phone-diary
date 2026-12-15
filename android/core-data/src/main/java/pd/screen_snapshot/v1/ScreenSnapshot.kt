@file:Suppress("PackageNaming", "ktlint:standard:package-name")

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
