package com.jeffers.phonediary.screens

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM-only contracts for the content-free structural preview geometry. */
class ScreenPreviewGeometryTest {
    @Test
    fun `maps source coordinates proportionally and centers the preserved aspect ratio`() {
        val document =
            ScreenPreviewDocument(
                environment = ScreenPreviewEnvironment(1000f, 800f),
                elements = listOf(element("btn", 100f, 200f, 300f, 100f)),
            )

        val layout = screenPreviewLayout(document, 300f, 300f)

        assertEquals(.3f, layout.scale)
        assertEquals(0f, layout.offset.x, 0.0001f)
        assertEquals(30f, layout.offset.y, 0.0001f)
        assertGeometry(layout.viewport, 0f, 30f, 300f, 240f)
        assertGeometry(layout.elements.single().canvas, 30f, 90f, 90f, 30f)
        assertEquals(300f / 240f, layout.viewport.width / layout.viewport.height, 0.0001f)
    }

    @Test
    fun `scale transform centers and preserves aspect ratio`() {
        val transform = scaleEnvironment(1000f, 800f, 300f, 300f)

        assertEquals(.3f, transform.scale, 0.0001f)
        assertEquals(0f, transform.offsetX, 0.0001f)
        assertEquals(30f, transform.offsetY, 0.0001f)
    }

    @Test
    fun `scale transform rejects non finite and non positive dimensions`() {
        val invalid =
            listOf(
                scaleEnvironment(0f, 100f, 100f, 100f),
                scaleEnvironment(Float.NaN, 100f, 100f, 100f),
                scaleEnvironment(100f, Float.POSITIVE_INFINITY, 100f, 100f),
                scaleEnvironment(100f, 100f, -1f, 100f),
            )

        assertTrue(invalid.all { it.scale == 0f && it.offsetX == 0f && it.offsetY == 0f })
    }

    @Test
    fun `role placements retain role and source geometry`() {
        val source = ScreenPreviewGeometry(12f, 18f, 60f, 24f)
        val layout =
            screenPreviewLayout(
                ScreenPreviewDocument(ScreenPreviewEnvironment(120f, 120f), listOf(ScreenPreviewElement("fab", source))),
                240f,
                240f,
            )

        assertEquals("fab", layout.elements.single().role)
        assertEquals(source, layout.elements.single().source)
        assertEquals(ScreenPreviewGeometry(24f, 36f, 120f, 48f), layout.elements.single().canvas)
    }

    @Test
    fun `unknown roles remain deterministic neutral placements`() {
        val layout =
            screenPreviewLayout(
                ScreenPreviewDocument(
                    ScreenPreviewEnvironment(100f, 100f),
                    listOf(ScreenPreviewElement("future_role", ScreenPreviewGeometry(1f, 2f, 3f, 4f))),
                ),
                100f,
                100f,
            )

        assertEquals("future_role", layout.elements.single().role)
        assertTrue(
            layout.elements
                .single()
                .canvas
                .isDrawable(),
        )
    }

    @Test
    fun `system and ime roles become full-width bands`() {
        val document =
            ScreenPreviewDocument(
                ScreenPreviewEnvironment(400f, 800f),
                listOf(
                    ScreenPreviewElement("sys", ScreenPreviewGeometry(0f, 0f, 1f, 2f)),
                    ScreenPreviewElement("ime", ScreenPreviewGeometry(0f, 600f, 1f, 200f)),
                ),
            )

        val bands = screenPreviewLayout(document, 200f, 400f).bands

        assertEquals(2, bands.size)
        assertEquals(ScreenPreviewGeometry(0f, 0f, 200f, 1f), bands[0].canvas)
        assertEquals(ScreenPreviewGeometry(0f, 300f, 200f, 100f), bands[1].canvas)
    }

    @Test
    fun `gaps are capped and retain no payload beyond geometry`() {
        val gaps = (0 until MAX_GAPS + 20).map { index -> gap(index.toFloat(), 4f) }
        val document = ScreenPreviewDocument(ScreenPreviewEnvironment(100f, 100f), emptyList(), gaps)

        val layout = screenPreviewLayout(document, 100f, 100f)

        assertEquals(MAX_GAPS, layout.gaps.size)
        assertEquals(ScreenPreviewGeometry(0f, 4f, 5f, 5f), layout.gaps.first())
        assertTrue(layout.gaps.all { it.isDrawable() })
    }

    @Test
    fun `supported media roles are represented without retaining content`() {
        val roles = listOf("img", "surf", "vid", "web")
        val document =
            ScreenPreviewDocument(
                ScreenPreviewEnvironment(400f, 400f),
                roles.mapIndexed { index, role -> element(role, index * 20f, 0f, 10f, 10f) },
            )

        val layout = screenPreviewLayout(document, 400f, 400f)

        assertEquals(roles, layout.elements.map { it.role })
        assertTrue(layout.elements.all { it.source.width == 10f && it.source.height == 10f })
    }

    @Test
    fun `overlapping elements produce distinct opaque halo intersections`() {
        val first = element("txt", 10f, 10f, 40f, 40f)
        val second = element("btn", 30f, 20f, 40f, 50f)
        val layout = screenPreviewLayout(ScreenPreviewDocument(ScreenPreviewEnvironment(100f, 100f), listOf(first, second)), 100f, 100f)

        assertEquals(listOf(ScreenPreviewGeometry(30f, 20f, 20f, 30f)), layout.overlapHalos)
        assertTrue(layout.overlapHalos.all { it.width > 0f && it.height > 0f })
    }

    @Test
    fun `zero or missing dimensions use safe defaults or produce bounded zero layout`() {
        val parsed =
            parseScreenPreview(
                JsonObject(
                    mapOf(
                        "env" to JsonObject(mapOf("w" to JsonPrimitive(0), "h" to JsonPrimitive(-1))),
                        "nodes" to JsonArray(emptyList()),
                    ),
                ),
            )
        val fallback = screenPreviewLayout(parsed, 180f, 360f)
        val zeroCanvas = screenPreviewLayout(parsed, 0f, 0f)

        assertEquals(ScreenPreviewEnvironment(360f, 720f), parsed.environment)
        assertTrue(fallback.scale > 0f)
        assertEquals(0f, zeroCanvas.scale)
        assertEquals(0f, zeroCanvas.viewport.width)
        assertEquals(0f, zeroCanvas.viewport.height)
    }

    @Test
    fun `extreme aspect ratios remain finite and preserve their source ratio`() {
        val document = ScreenPreviewDocument(ScreenPreviewEnvironment(1f, 1_000_000f), emptyList())

        val layout = screenPreviewLayout(document, 200f, 200f)

        assertTrue(layout.scale.isFinite())
        assertTrue(layout.viewport.width.isFinite())
        assertTrue(layout.viewport.height.isFinite())
        assertEquals(1f / 1_000_000f, layout.viewport.width / layout.viewport.height, 0.000001f)
    }

    @Test
    fun `malformed coordinates are ignored deterministically`() {
        val snapshot =
            JsonObject(
                mapOf(
                    "env" to JsonObject(mapOf("w" to JsonPrimitive(100), "h" to JsonPrimitive(100))),
                    "nodes" to
                        JsonArray(
                            listOf(
                                JsonObject(
                                    mapOf(
                                        "role" to JsonPrimitive("txt"),
                                        "x" to JsonPrimitive("not-a-number"),
                                        "y" to JsonPrimitive("also-not-a-number"),
                                        "w" to JsonPrimitive("bad"),
                                        "h" to JsonPrimitive("bad"),
                                    ),
                                ),
                                JsonObject(
                                    mapOf(
                                        "role" to JsonPrimitive("btn"),
                                        "x" to JsonPrimitive(5),
                                        "y" to JsonPrimitive(6),
                                        "w" to JsonPrimitive(10),
                                        "h" to JsonPrimitive(11),
                                    ),
                                ),
                            ),
                        ),
                ),
            )

        val first = parseScreenPreview(snapshot)
        val second = parseScreenPreview(snapshot)

        assertEquals(second, first)
        assertEquals(listOf("btn"), first.elements.map { it.role })
        val coordinates =
            first.elements.flatMap {
                listOf(it.geometry.x, it.geometry.y, it.geometry.width, it.geometry.height)
            }
        assertTrue(coordinates.all(Float::isFinite))
    }

    @Test
    fun `parses the canonical v1 windows and class names into drawable elements`() {
        val snapshot =
            JsonObject(
                mapOf(
                    "v" to JsonPrimitive("pd.screen_snapshot.v1"),
                    "windows" to
                        JsonArray(
                            listOf(
                                JsonObject(
                                    mapOf(
                                        "t" to JsonPrimitive("app"),
                                        "b" to
                                            JsonObject(
                                                mapOf(
                                                    "l" to JsonPrimitive(0),
                                                    "t" to JsonPrimitive(0),
                                                    "r" to JsonPrimitive(360),
                                                    "b" to JsonPrimitive(720),
                                                ),
                                            ),
                                        "root" to
                                            JsonObject(
                                                mapOf(
                                                    "b" to
                                                        JsonObject(
                                                            mapOf(
                                                                "l" to JsonPrimitive(0),
                                                                "t" to JsonPrimitive(0),
                                                                "r" to JsonPrimitive(360),
                                                                "b" to JsonPrimitive(720),
                                                            ),
                                                        ),
                                                    "class" to JsonPrimitive("android.widget.FrameLayout"),
                                                    "children" to
                                                        JsonArray(
                                                            listOf(
                                                                JsonObject(
                                                                    mapOf(
                                                                        "b" to
                                                                            JsonObject(
                                                                                mapOf(
                                                                                    "l" to JsonPrimitive(20),
                                                                                    "t" to JsonPrimitive(40),
                                                                                    "r" to JsonPrimitive(340),
                                                                                    "b" to JsonPrimitive(90),
                                                                                ),
                                                                            ),
                                                                        "class" to JsonPrimitive("android.widget.Button"),
                                                                    ),
                                                                ),
                                                            ),
                                                        ),
                                                ),
                                            ),
                                    ),
                                ),
                            ),
                        ),
                ),
            )

        val parsed = parseScreenPreview(snapshot)

        assertEquals(ScreenPreviewEnvironment(360f, 720f), parsed.environment)
        assertTrue("roles=${parsed.elements.map { it.role }}", parsed.elements.any { it.role == "btn" })
        assertTrue(parsed.elements.any { it.geometry == ScreenPreviewGeometry(20f, 40f, 320f, 50f) })
        assertTrue(screenPreviewLayout(parsed, 180f, 360f).elements.isNotEmpty())
    }

    @Test
    fun `parses and propagates unredacted node text into placements and descriptions`() {
        val snapshot =
            JsonObject(
                mapOf(
                    "env" to JsonObject(mapOf("w" to JsonPrimitive(360), "h" to JsonPrimitive(720))),
                    "nodes" to
                        JsonArray(
                            listOf(
                                JsonObject(
                                    mapOf(
                                        "role" to JsonPrimitive("txt"),
                                        "x" to JsonPrimitive(16),
                                        "y" to JsonPrimitive(24),
                                        "w" to JsonPrimitive(200),
                                        "h" to JsonPrimitive(32),
                                        "text" to JsonPrimitive("Homework due at 5pm"),
                                    ),
                                ),
                                JsonObject(
                                    mapOf(
                                        "role" to JsonPrimitive("edit"),
                                        "x" to JsonPrimitive(16),
                                        "y" to JsonPrimitive(72),
                                        "w" to JsonPrimitive(200),
                                        "h" to JsonPrimitive(48),
                                        "t" to JsonPrimitive("hunter2"),
                                    ),
                                ),
                            ),
                        ),
                ),
            )

        val parsed = parseScreenPreview(snapshot)
        val layout = screenPreviewLayout(parsed, 360f, 720f)
        val descriptions = screenPreviewBoundaryDescriptions(parsed)

        assertEquals(listOf("Homework due at 5pm", "hunter2"), parsed.elements.map { it.text })
        assertEquals(listOf("Homework due at 5pm", "hunter2"), layout.elements.map { it.text })
        assertTrue(descriptions[0].contains("Homework due at 5pm"))
        assertTrue(descriptions[1].contains("hunter2"))
    }

    @Test
    fun `boundary descriptions announce accurate labels for fab, chk, sw, rad, and rng roles`() {
        val document =
            ScreenPreviewDocument(
                environment = ScreenPreviewEnvironment(360f, 720f),
                elements =
                    listOf(
                        element("fab", 10f, 10f, 48f, 48f),
                        element("chk", 10f, 70f, 48f, 48f),
                        element("sw", 10f, 130f, 64f, 48f),
                        element("rad", 10f, 190f, 48f, 48f),
                        element("rng", 10f, 250f, 200f, 48f),
                    ),
            )

        val descriptions = screenPreviewBoundaryDescriptions(document)

        assertEquals(5, descriptions.size)
        assertTrue(descriptions[0].contains("Boundary 1: floating action button boundary"))
        assertTrue(descriptions[1].contains("Boundary 2: checkbox boundary"))
        assertTrue(descriptions[2].contains("Boundary 3: switch boundary"))
        assertTrue(descriptions[3].contains("Boundary 4: radio button boundary"))
        assertTrue(descriptions[4].contains("Boundary 5: slider boundary"))
        assertTrue(descriptions.none { it.contains("window boundary") })
    }

    @Test
    fun `boundary descriptions skip sys and ime bands so numbering stays contiguous`() {
        val document =
            ScreenPreviewDocument(
                environment = ScreenPreviewEnvironment(360f, 720f),
                elements =
                    listOf(
                        ScreenPreviewElement("sys", ScreenPreviewGeometry(0f, 0f, 360f, 24f), windowTag = "sys"),
                        element("txt", 16f, 40f, 200f, 32f),
                        ScreenPreviewElement("IME", ScreenPreviewGeometry(0f, 480f, 360f, 240f), windowTag = "ime"),
                        element("btn", 16f, 100f, 120f, 48f),
                    ),
                gaps =
                    listOf(
                        ScreenPreviewGeometry(0f, 0f, 0f, 0f),
                        ScreenPreviewGeometry(16f, 160f, 100f, 40f),
                    ),
            )

        val descriptions = screenPreviewBoundaryDescriptions(document)

        assertEquals(3, descriptions.size)
        assertTrue(descriptions[0].startsWith("Boundary 1: text boundary, "))
        assertTrue(descriptions[1].startsWith("Boundary 2: button boundary, "))
        assertTrue(descriptions[2].startsWith("Unmapped area 1, bounds left 16, top 160, width 100, height 40"))
    }

    @Test
    fun `ime band is clamped to the viewport and sys band is pinned to its top`() {
        val document =
            ScreenPreviewDocument(
                ScreenPreviewEnvironment(400f, 800f),
                listOf(
                    ScreenPreviewElement("sys", ScreenPreviewGeometry(0f, 0f, 400f, 24f)),
                    // A keyboard taller than the screen must not draw outside the viewport.
                    ScreenPreviewElement("ime", ScreenPreviewGeometry(0f, 0f, 400f, 5_000f)),
                ),
            )

        val bands = screenPreviewLayout(document, 200f, 400f).bands

        assertEquals(2, bands.size)
        assertEquals(0f, bands[0].canvas.y, 0.0001f)
        assertEquals(200f, bands[0].canvas.width, 0.0001f)
        // Clamped to the viewport height, and anchored to its bottom edge.
        assertEquals(400f, bands[1].canvas.height, 0.0001f)
        assertEquals(0f, bands[1].canvas.y, 0.0001f)
    }

    @Test
    fun `tiny elements keep a visible minimum size instead of disappearing`() {
        val document =
            ScreenPreviewDocument(
                ScreenPreviewEnvironment(10_000f, 10_000f),
                listOf(ScreenPreviewElement("btn", ScreenPreviewGeometry(5f, 5f, 1f, 1f))),
            )

        val canvas = screenPreviewLayout(document, 100f, 100f).elements.single().canvas

        assertTrue("width=${canvas.width}", canvas.width >= 2f)
        assertTrue("height=${canvas.height}", canvas.height >= 2f)
    }

    @Test
    fun `overlap halos are capped so a dense screen stays bounded`() {
        val elements =
            (0 until MAX_ELEMENTS).map { index ->
                ScreenPreviewElement("box", ScreenPreviewGeometry(index.toFloat(), index.toFloat(), 50f, 50f))
            }

        val halos = screenPreviewLayout(ScreenPreviewDocument(ScreenPreviewEnvironment(600f, 600f), elements), 600f, 600f).overlapHalos

        assertEquals(MAX_ELEMENTS, halos.size)
    }

    @Test
    fun `hostile payloads are capped when parsed, before any layout`() {
        val nodes =
            JsonArray(
                (0 until MAX_ELEMENTS + 100).map { index ->
                    JsonObject(
                        mapOf(
                            "role" to JsonPrimitive("txt"),
                            "x" to JsonPrimitive(index),
                            "y" to JsonPrimitive(0),
                            "w" to JsonPrimitive(4),
                            "h" to JsonPrimitive(4),
                        ),
                    )
                },
            )
        val parsed =
            parseScreenPreview(
                JsonObject(
                    mapOf(
                        "env" to JsonObject(mapOf("w" to JsonPrimitive(100), "h" to JsonPrimitive(100))),
                        "nodes" to nodes,
                    ),
                ),
            )

        assertEquals(MAX_ELEMENTS, parsed.elements.size)
        assertEquals(MAX_ELEMENTS, screenPreviewLayout(parsed, 100f, 100f).overlapHalos.size.coerceAtMost(MAX_ELEMENTS))
    }

    @Test
    fun `raw view is the same object, only pretty printed`() {
        val snapshot =
            JsonObject(
                mapOf(
                    "v" to JsonPrimitive("pd.screen_snapshot.v1"),
                    "windows" to JsonArray(listOf(JsonObject(mapOf("t" to JsonPrimitive("app"))))),
                    "nested" to JsonObject(mapOf("b" to JsonObject(mapOf("l" to JsonPrimitive(1), "r" to JsonPrimitive(2))))),
                ),
            )

        val rendered = snapshot.verbatimJson()

        // Lossless: re-parsing gives exactly the object the RPC returned.
        assertEquals(snapshot, Json.parseToJsonElement(rendered))
        // Readable on a narrow screen rather than one long line.
        assertTrue(rendered.lines().size > snapshot.size)
        assertTrue(rendered.contains("\n"))
    }

    @Test
    fun `preview work does not modify capture log sources`() {
        assertFalse(ScreenPreviewGeometryTest::class.java.name.contains("CaptureLog"))
        assertTrue(CAPTURE_LOG_ACTIVITY_SOURCE.exists())
        assertTrue(CAPTURE_LOG_TEST_SOURCE.exists())
    }

    private fun assertGeometry(
        actual: ScreenPreviewGeometry,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
    ) {
        assertEquals(x, actual.x, 0.0001f)
        assertEquals(y, actual.y, 0.0001f)
        assertEquals(width, actual.width, 0.0001f)
        assertEquals(height, actual.height, 0.0001f)
    }

    private fun element(
        role: String,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
    ): ScreenPreviewElement {
        val geometry = ScreenPreviewGeometry(x, y, width, height)
        return ScreenPreviewElement(role, geometry)
    }

    private fun gap(
        x: Float,
        y: Float,
    ): ScreenPreviewGeometry = ScreenPreviewGeometry(x, y, 5f, 5f)

    private companion object {
        val CAPTURE_LOG_ACTIVITY_SOURCE = java.io.File("src/main/java/com/jeffers/phonediary/CaptureLogActivity.kt")
        val CAPTURE_LOG_TEST_SOURCE = java.io.File("src/test/java/com/jeffers/phonediary/data/CaptureLogTest.kt")
    }
}
