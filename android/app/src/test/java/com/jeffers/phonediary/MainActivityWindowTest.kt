package com.jeffers.phonediary

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The window wiring of the activity, which no screen capture can reach.
 *
 * `enableEdgeToEdge()` only matters if it runs before the decor is laid out, and the
 * screen only stays clear of the system bars if it is drawn inside `AppSurface`, which is
 * the one place that insets. The visual matrix paints `AppSurface` directly, so it would
 * stay green if either line were moved or dropped; this pins the wiring in the activity
 * itself.
 */
class MainActivityWindowTest {
    @Test
    fun `the activity enables edge-to-edge before the decor exists and draws through the app surface`() {
        val main = codeOnly(mainSource("java/com/jeffers/phonediary/MainActivity.kt"))
        val enable = main.indexOf("enableEdgeToEdge()")
        val superCreate = main.indexOf("super.onCreate(")
        assertTrue(
            "enableEdgeToEdge() must run before super.onCreate(), or the first frame is " +
                "drawn inside the old bars; found at $enable and $superCreate",
            enable in 0 until superCreate,
        )

        val setContent = main.indexOf("setContent {")
        val appSurface = main.indexOf("AppSurface {", setContent)
        val screen = main.indexOf("MainScreen(", setContent)
        assertTrue(
            "the screen must be drawn inside AppSurface so the window insets it once: " +
                "setContent=$setContent AppSurface=$appSurface MainScreen=$screen",
            setContent in 0..appSurface && appSurface in setContent..screen,
        )
    }
}
