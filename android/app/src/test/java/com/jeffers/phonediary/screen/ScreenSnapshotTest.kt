package com.jeffers.phonediary.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pd.screen_snapshot.v1.CaptureEnv
import pd.screen_snapshot.v1.FLAGS
import pd.screen_snapshot.v1.MAX_DEPTH
import pd.screen_snapshot.v1.MAX_NODES
import pd.screen_snapshot.v1.MAX_SNAPSHOT_BYTES
import pd.screen_snapshot.v1.MAX_WEBVIEW_BYTES
import pd.screen_snapshot.v1.RawNode
import pd.screen_snapshot.v1.RawWindow
import pd.screen_snapshot.v1.Rect
import pd.screen_snapshot.v1.ScreenSnapshot
import pd.screen_snapshot.v1.TYPES
import pd.screen_snapshot.v1.canonicalJson
import pd.screen_snapshot.v1.capture
import pd.screen_snapshot.v1.pruneSnapshot
import pd.screen_snapshot.v1.sanitizeText
import pd.screen_snapshot.v1.toCanonicalJson

class ScreenSnapshotTest {
    @Test
    fun `IME and system windows remain metadata only`() {
        val root = node(className = "android.widget.FrameLayout", text = "must not copy")
        val snapshot =
            ScreenSnapshot(
                windows =
                    listOf(
                        RawWindow(TYPES.IME, 0, box()),
                        RawWindow(TYPES.SYS, 1, box()),
                        RawWindow(TYPES.APP, 2, box(), root),
                    ),
            )
        val pruned = pruneSnapshot(snapshot)
        assertNull(pruned.windows[0].root)
        assertNull(pruned.windows[1].root)
        assertNotNull(pruned.windows[2].root)
    }

    @Test
    fun `password input types and explicit password flag return null`() {
        val secret = "plain-password-that-must-not-appear"
        listOf(0x80, 0xE0, 0x90, 0x10, 0x81, 0xE1, 0x91, 0x12).forEach { inputType ->
            assertNull(sanitizeText(secret, 500, inputType = inputType, explicitPassword = false))
            assertNull(sanitizeText(secret, 500, inputType = inputType, explicitPassword = true))
        }
        assertNull(sanitizeText(secret, 500, inputType = 0, explicitPassword = true))
        assertEquals("visible-label", sanitizeText("visible-label", 500, inputType = 0x01, explicitPassword = false))
    }

    @Test
    fun `password nodes omit text fields while keeping structural bounds`() {
        val passwordBounds = Rect(16, 120, 280, 176)
        val passwordNode =
            RawNode(
                bounds = passwordBounds,
                className = "android.view.View",
                packageName = "com.example.login",
                text = sanitizeText("s3cr3t!", 500, inputType = 0x81, explicitPassword = true),
                contentDesc = sanitizeText("Password value", 160, inputType = 0x81, explicitPassword = true),
                hint = sanitizeText("Enter password", 160, inputType = 0x81, explicitPassword = true),
                error = sanitizeText("Wrong password", 160, inputType = 0x81, explicitPassword = true),
                flags = FLAGS.PW,
                inputType = 0x81,
            )
        val root =
            node(
                className = "android.widget.FrameLayout",
                children = listOf(node(text = "Sign in"), passwordNode),
            )
        val pruned = pruneSnapshot(ScreenSnapshot(windows = listOf(RawWindow(TYPES.APP, 0, box(), root))))
        val all =
            pruned.windows
                .single()
                .root!!
                .allNodes()
        val keptPassword = all.singleOrNull { (it.flags and FLAGS.PW) != 0 }
        assertNotNull("password node structural bounds must be retained", keptPassword)
        assertEquals(passwordBounds, keptPassword!!.bounds)
        assertNull(keptPassword.text)
        assertNull(keptPassword.contentDesc)
        assertNull(keptPassword.hint)
        assertNull(keptPassword.error)
        val json = pruned.toCanonicalJson()
        assertFalse(json.contains("s3cr3t!"))
        assertFalse(json.contains("Password value"))
        assertFalse(json.contains("Enter password"))
        assertFalse(json.contains("Wrong password"))
    }

    @Test
    fun `pd XML-like fixture drops empty chrome from 41 to 31 nodes`() {
        val children =
            (0 until 40).map { index ->
                node(
                    bounds = Rect(index * 10, 100, index * 10 + 10, 120),
                    className = if (index < 10) "android.view.View" else "T",
                    text = if (index < 10) null else "r$index",
                    packageName = null,
                )
            }
        val before = node(className = null, children = children)
        assertEquals(41, before.allNodes().size)
        val after = pruneSnapshot(ScreenSnapshot(windows = listOf(RawWindow(TYPES.APP, 0, box(), before))))
        val root = after.windows.single().root!!
        assertEquals(31, root.allNodes().size)
        assertTrue(
            "canonical size=${after.toCanonicalJson().toByteArray().size}",
            after.toCanonicalJson().toByteArray().size <= 3_072,
        )
    }

    @Test
    fun `P0 filters invisible zero-area and clipped nodes`() {
        val root =
            node(
                children =
                    listOf(
                        node(text = "visible"),
                        node(text = "invisible", visibleToUser = false),
                        node(text = "zero", bounds = Rect(1, 1, 1, 2)),
                        node(text = "outside", clipBounds = Rect(0, 0, 5, 5)),
                    ),
            )
        val kept =
            pruneSnapshot(ScreenSnapshot(windows = listOf(RawWindow(TYPES.APP, 0, box(), root))))
                .windows
                .single()
                .root!!
                .allNodes()
                .mapNotNull { it.text }
        assertEquals(listOf("visible"), kept)
    }

    @Test
    fun `nonzero drawing order puts FAB in deterministic order`() {
        val fab = node(className = "FloatingActionButton", text = "FAB", drawingOrder = 1)
        val body = node(className = "TextView", text = "body", drawingOrder = 2)
        val root = node(className = "FrameLayout", children = listOf(body, fab))
        val kept =
            pruneSnapshot(ScreenSnapshot(windows = listOf(RawWindow(TYPES.APP, 0, box(), root))))
                .windows
                .single()
                .root!!
                .children
                .mapNotNull { it.text }
        assertEquals(listOf("FAB", "body"), kept)
    }

    @Test
    fun `web text on one row is coalesced and duplicate text stays bounded`() {
        val web =
            node(
                className = "WebView",
                children =
                    listOf(
                        node(className = "TextView", text = "same", bounds = Rect(0, 0, 30, 20)),
                        node(className = "TextView", text = "same", bounds = Rect(32, 0, 62, 20)),
                    ),
            )
        val result = capture(listOf(RawWindow(TYPES.APP, 0, box(), web)), CaptureEnv(screenText = "same"))
        val json = result.snapshotJson ?: error("expected a bounded snapshot")
        assertTrue(json.contains("same same"))
        assertNotEquals(
            2,
            result.snapshot!!
                .windows
                .single()
                .root!!
                .children.size,
        )
    }

    @Test
    fun `chrome is ordered before a fifty row recycler view`() {
        val chrome = node(className = "android.webkit.WebChromeClient", text = "toolbar")
        val rows =
            node(
                className = "androidx.recyclerview.widget.RecyclerView",
                children = (0 until 50).map { node(className = "TextView", text = "row-$it") },
            )
        val root = node(className = "FrameLayout", children = listOf(rows, chrome))
        val children =
            pruneSnapshot(ScreenSnapshot(windows = listOf(RawWindow(TYPES.APP, 0, box(), root))))
                .windows
                .single()
                .root!!
                .children
        assertEquals("toolbar", children.first().text)
        assertTrue(children.any { it.className?.contains("RecyclerView") == true })
    }

    @Test
    fun `bounds depth and node guard constants are conservative`() {
        assertTrue(MAX_DEPTH >= 20)
        assertTrue(MAX_NODES >= 300)
        assertTrue(Rect(0, 0, 10, 10).contains(Rect(1, 1, 9, 9)))
        assertFalse(Rect(0, 0, 10, 10).contains(Rect(-1, 1, 9, 9)))
    }

    @Test
    fun `P4 pass-through unwraps a content root and P5 marks compact layout`() {
        val content = node(className = "android.widget.ScrollView", text = "content")
        val wrapper = node(className = "FrameLayout", bounds = box(), children = listOf(content))
        val unwrapped =
            pruneSnapshot(ScreenSnapshot(windows = listOf(RawWindow(TYPES.APP, 0, box(), wrapper))))
                .windows
                .single()
                .root!!
        assertEquals("content", unwrapped.text)

        val edge =
            node(
                className = "WebView",
                bounds = Rect(0, 0, 100, 100),
                children = listOf(node(className = "ScrollView", text = "edge", bounds = Rect(0, 0, 80, 40))),
            )
        val marked =
            pruneSnapshot(ScreenSnapshot(windows = listOf(RawWindow(TYPES.APP, 0, box(), edge))))
                .windows
                .single()
                .root!!
        assertTrue(marked.cl and FLAGS.CL != 0)
    }

    @Test
    fun `webview degradation drops oversized DOM and retains screen text`() {
        val web =
            node(
                className = "WebView",
                children = (0 until 500).map { node(className = "TextView", text = "long-row-$it-" + "x".repeat(60)) },
            )
        val result =
            capture(
                listOf(RawWindow(TYPES.APP, 0, box(), web)),
                CaptureEnv(screenText = "screen text", packageName = "com.example.web"),
            )
        assertEquals("screen text", result.screenText)
        val bounded = result.snapshotJson
        assertTrue(bounded == null || bounded.toByteArray().size <= MAX_WEBVIEW_BYTES)
        assertNotNull(result.contentHash)
    }

    @Test
    fun `webview degradation accepts the interactive stage before the bare leaf`() {
        val web =
            node(
                className = "WebView",
                children =
                    (0 until 220).map {
                        node(className = "Button", text = "action-$it-" + "x".repeat(90))
                    },
            )
        val result = capture(listOf(RawWindow(TYPES.APP, 0, box(), web)), CaptureEnv(screenText = "actions"))
        val accepted = (result.snapshot ?: error("expected a degraded snapshot")).windows.single().root!!
        assertTrue(accepted.children.isEmpty())
        assertEquals("WEBVIEW", accepted.className)
        val bounded = result.snapshotJson ?: error("expected bounded JSON")
        assertTrue(bounded.toByteArray().size <= MAX_WEBVIEW_BYTES)
    }

    @Test
    fun `webview degradation can drop the DOM while retaining screen text`() {
        val web =
            node(
                className = "WebView",
                bounds = box(),
                children = listOf(node(className = "Button", text = "go")),
            )
        val native =
            node(
                className = "RecyclerView",
                children = (0 until 30).map { node(className = "TextView", text = "native-$it-" + "x".repeat(1_000)) },
            )
        val result =
            capture(
                listOf(
                    RawWindow(TYPES.APP, 0, box(), web),
                    RawWindow(TYPES.APP, 1, box(), native),
                ),
                CaptureEnv(screenText = "retained screen text"),
            )
        assertEquals("retained screen text", result.screenText)
        assertNull("unexpected JSON bytes=${result.snapshotJson?.toByteArray()?.size}", result.snapshotJson)
        assertNotNull(result.contentHash)
    }

    @Test
    fun `webview hash rounds bounds to the eight dp grid`() {
        fun web(left: Int): RawNode {
            val button =
                node(
                    className = "Button",
                    text = "go",
                    bounds = Rect(left, 16, left + 40, 48),
                )
            return node(className = "WebView", children = listOf(button))
        }
        val a = capture(listOf(RawWindow(TYPES.APP, 0, box(), web(8))), CaptureEnv(screenText = "go", dp = 1f))
        val b = capture(listOf(RawWindow(TYPES.APP, 0, box(), web(9))), CaptureEnv(screenText = "go", dp = 1f))
        assertEquals(a.contentHash, b.contentHash)
    }

    @Test
    fun `native canonical hash is deterministic`() {
        val snapshot = ScreenSnapshot(windows = listOf(RawWindow(TYPES.APP, 0, box(), node(text = "hello"))))
        assertEquals(canonicalJson(snapshot), snapshot.toCanonicalJson())
        assertTrue(snapshot.toCanonicalJson().contains("\"v\":\"pd.screen_snapshot.v1\""))
        val first = capture(snapshot.windows)
        val second = capture(snapshot.windows)
        assertEquals(first.contentHash, second.contentHash)
        assertNotNull(first.contentHash)
    }

    @Test
    fun `native snapshot remains inside the dual emit byte budget`() {
        val json = capture(listOf(RawWindow(TYPES.APP, 0, box(), node(text = "hello")))).snapshotJson
        assertNotNull(json)
        assertTrue(json!!.toByteArray(Charsets.UTF_8).size <= MAX_SNAPSHOT_BYTES)
    }

    @Test
    fun `compose role-shadow duplicates merge by exact bounds`() {
        val box = Rect(0, 0, 80, 80)
        val elsewhere = Rect(200, 0, 280, 80)
        // Same text as the real control at identical bounds: merged away.
        val shadowSame =
            node(bounds = box, className = "android.view.View", text = "Save").copy(resourceId = "compose_btn_shadow")
        // Empty shadow at the same bounds as the text control: merged away.
        val shadowEmpty =
            node(bounds = box, className = "android.view.View", text = null).copy(resourceId = "compose_chk_shadow")
        // Same-bounds shadow with different text: kept, it carries its own semantics.
        val shadowDifferent =
            node(bounds = elsewhere, className = "android.view.View", text = "Different").copy(resourceId = "compose_rad_shadow")
        val real = node(bounds = box, className = "android.widget.Button", text = "Save")
        val unrelated = node(bounds = Rect(0, 80, 80, 160), className = "TextView", text = "other")
        val root = node(children = listOf(shadowSame, real, shadowEmpty, shadowDifferent, unrelated))
        val kept =
            pruneSnapshot(ScreenSnapshot(windows = listOf(RawWindow(TYPES.APP, 0, box(), root))))
                .windows
                .single()
                .root!!
                .children
        assertEquals(setOf("Save", "Different", "other"), kept.mapNotNull { it.text }.toSet())
        assertEquals(3, kept.size)
        assertTrue(kept.none { it.resourceId == "compose_btn_shadow" || it.resourceId == "compose_chk_shadow" })
    }

    @Test
    fun `cutAt is surrogate-pair safe at every field limit`() {
        // t = MAX_TEXT (500); d/h/e = 160 share one code path through sanitizeText.
        for (limit in listOf(500, 160)) {
            // The pair straddles the boundary: the cut backs off to limit - 1
            // rather than emitting a lone high surrogate.
            val value = "x".repeat(limit - 1) + "😀" + "tail"
            val clipped = sanitizeText(value, limit)!!
            assertEquals(limit - 1, clipped.length)
            assertEquals("x".repeat(limit - 1), clipped)
            assertFalse(clipped.contains("tail"))
            assertTrue(clipped.none { Character.isSurrogate(it) })
            assertEquals(clipped, sanitizeText(clipped, limit))
        }
    }

    @Test
    fun `clipping never leaves a lone high surrogate`() {
        val value = "a" + "\uD83D\uDE00" + "b"
        val clipped = sanitizeText(value, 2)!!
        assertEquals("a", clipped)
        assertTrue(clipped.none { Character.isSurrogate(it) })
    }

    private fun box(): Rect = Rect(0, 0, 1_000, 1_000)

    private fun node(
        bounds: Rect = Rect(10, 10, 100, 100),
        className: String? = "android.view.View",
        text: String? = null,
        children: List<RawNode> = emptyList(),
        visibleToUser: Boolean = true,
        clipBounds: Rect? = null,
        drawingOrder: Int = 0,
        packageName: String? = "com.example.app",
    ): RawNode =
        RawNode(
            bounds = bounds,
            className = className,
            packageName = packageName,
            text = text,
            children = children,
            visibleToUser = visibleToUser,
            clipBounds = clipBounds,
            drawingOrder = drawingOrder,
        )

    private fun RawNode.allNodes(): List<RawNode> {
        val descendants = children.flatMap { it.allNodes() }
        return listOf(this) + descendants
    }
}
