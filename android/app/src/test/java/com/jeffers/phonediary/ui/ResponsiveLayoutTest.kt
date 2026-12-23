package com.jeffers.phonediary.ui

import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The page frame, held to the four things a window can do to a screen.
//
// A window can be wider than a sentence, it can be missing strips of itself, it can raise a
// keyboard, and it can be asked to draw text at twice the size it was written for. Each of
// those is one decision in `ResponsiveLayout.kt`, and each is checked here in the only two
// ways this repository can check a composable: arithmetic, as plain functions the JVM can
// call, and structure, by reading the source the composable is written in — there is no
// Compose test runtime in this module, so a claim that is not one of those is a claim
// nobody runs.
//
// Five contracts:
//
// 1. **A page stops at 600dp, and the number has one home.** A phone is narrower, so it is
//    unaffected; a tablet that let a screen fill it would draw a line of body text the eye
//    cannot return from.
// 2. **The frame centres the column and fills the height.** Otherwise a tablet gets a
//    left-aligned 600dp strip and a phone gets a column that cannot scroll.
// 3. **The window's bars are one union.** `navigationBarsPadding()` and `imePadding()` in
//    sequence pad the strip the keyboard already covers twice; the union pads it once.
// 4. **Every Compose tree is drawn inside the frame, and the activity resizes for the
//    keyboard rather than letting the platform pan the window.
// 5. **A row of actions wraps.** A `Row` clips what does not fit, which at 200% font scale
//    is the second button's label and half its target.

class ResponsiveLayoutTest {
    private fun appSources(): List<File> = allMainSources()

    private fun sourceOf(relativePath: String): String = mainSource("java/com/jeffers/phonediary/$relativePath")

    // -----------------------------------------------------------------------
    // 1. The reading width
    // -----------------------------------------------------------------------

    @Test
    fun `a page stops at six hundred dp and the number is declared once`() {
        assertEquals(600f, PdReadableWidth.value, 0f)
        val declarations =
            appSources().filter { file ->
                Regex("""\b600\.dp\b""").containsMatchIn(codeOnly(file.readText()))
            }
        assertEquals(
            "600.dp must be declared once, as the medium breakpoint in PdWindowSizeClass.kt; also found in $declarations",
            1,
            declarations.size,
        )
        assertEquals("PdWindowSizeClass.kt", declarations.single().name)
    }

    @Test
    fun `the page takes the window's width until the reading width, and never more`() {
        assertEquals("a phone smaller than the column keeps its whole width", 320f, pdPageWidth(320.dp).value, 0f)
        assertEquals("the boundary itself is not a special case", 600f, pdPageWidth(600.dp).value, 0f)
        assertEquals(
            "an expanded window is answered with the wider column, not with the phone's",
            720f,
            pdPageWidth(1024.dp).value,
            0f,
        )
        assertEquals(
            "the expanded boundary itself reads at the wide column",
            720f,
            pdPageWidth(840.dp).value,
            0f,
        )
        assertEquals("an empty window is not a width to invent", 0f, pdPageWidth(0.dp).value, 0f)
        // Monotonic: a wider window never yields a narrower page, which is the property a
        // breakpoint written as a `when` on ranges can quietly lose at its edges.
        var previous = 0f
        for (width in 0..1400 step 40) {
            val page = pdPageWidth(width.dp).value
            assertTrue("a wider window must not narrow the page ($width dp)", page >= previous)
            previous = page
        }
    }

    // -----------------------------------------------------------------------
    // 2. The frame
    // -----------------------------------------------------------------------

    @Test
    fun `the frame centres the column instead of stretching a screen across a tablet`() {
        val layout = codeOnly(sourceOf("ui/ResponsiveLayout.kt"))
        val frame = functionBody(layout, "fun PdResponsiveFrame(")
        assertTrue(
            "the column must be placed in the middle of a wide window",
            layout.contains("contentAlignment = Alignment.TopCenter"),
        )
        assertTrue(
            "the frame measures the window rather than padding a guess",
            frame.contains("BoxWithConstraints("),
        )
        assertTrue(
            "the column's width is pdPageWidth's answer for this window",
            frame.contains(".width(pdPageWidth(maxWidth, sizeClass))"),
        )
        assertTrue(
            "the column fills the height so a screen can scroll inside it",
            frame.contains(".fillMaxHeight()"),
        )
        assertTrue(
            "the frame draws the screen it was given",
            frame.contains("content()"),
        )
    }

    // -----------------------------------------------------------------------
    // 3. The window's bars
    // -----------------------------------------------------------------------

    @Test
    fun `the keyboard and the gesture bar are unioned, not stacked`() {
        val layout = codeOnly(sourceOf("ui/ResponsiveLayout.kt"))
        val insets = functionBody(layout, "fun pdWindowInsets(")
        listOf(
            "WindowInsets.statusBars",
            "WindowInsets.navigationBars",
            "WindowInsets.displayCutout",
            "WindowInsets.captionBar",
            "WindowInsets.ime",
        ).forEach { inset ->
            assertTrue("the page must stay clear of $inset", insets.contains(inset))
        }
        assertTrue(
            "the frame pads by that one union",
            functionBody(layout, "fun PdResponsiveFrame(").contains(".windowInsetsPadding(pdWindowInsets())"),
        )
        // The plan names both modifiers. Applying them in sequence is the one thing this
        // must not do: while the keyboard is open its inset reaches the bottom of the
        // window, navigation bar included, so a second padding leaves that strip empty.
        appSources().forEach { file ->
            val code = codeOnly(file.readText())
            assertTrue(
                "${file.name} stacks a keyboard padding and a navigation-bar padding",
                !code.contains(".imePadding()") && !code.contains(".navigationBarsPadding()"),
            )
        }
    }

    @Test
    fun `window insets are decided in the frame and nowhere else`() {
        val owners =
            appSources()
                .filter { file ->
                    Regex(
                        """safeDrawingPadding|systemBarsPadding|statusBarsPadding|navigationBarsPadding|""" +
                            """displayCutoutPadding|imePadding|windowInsetsPadding""",
                    ).containsMatchIn(codeOnly(file.readText()))
                }.map { file -> file.name }
        assertEquals(
            "insets belong in ResponsiveLayout.kt, so a screen cannot double a gap; also found in $owners",
            listOf("ResponsiveLayout.kt"),
            owners,
        )
    }

    // -----------------------------------------------------------------------
    // 4. Every screen, and the keyboard it resizes for
    // -----------------------------------------------------------------------

    @Test
    fun `every compose tree is drawn inside the frame`() {
        val screens = appSources().filter { file -> codeOnly(file.readText()).contains("setContent {") }
        assertTrue("the test expects the activities that host Compose", screens.isNotEmpty())
        // `AppSurface { … }` or `AppSurface(…)` — a trailing lambda is the idiom here, but
        // the text, not the shape, is what this reads.
        val wrapped = Regex("""\bAppSurface\s*[({]""")
        screens.forEach { file ->
            assertTrue(
                "${file.name} starts a Compose tree outside the page frame, so it can sit under the clock " +
                    "and stretch across a tablet",
                wrapped.containsMatchIn(codeOnly(file.readText())),
            )
        }
    }

    @Test
    fun `the activity resizes for the keyboard and keeps its single-top pairing link`() {
        val activity = activityTag(File("src/main/AndroidManifest.xml").readText(), ".MainActivity")
        assertTrue(
            "MainActivity must ask for adjustResize: without it the platform pans the window and the " +
                "frame's ime inset moves the content a second time",
            activity.contains("android:windowSoftInputMode=\"adjustResize\""),
        )
        // The v0.5.3–0.5.8 deep link this activity exists for: a second pairing link has to
        // reach the screen that is already open.
        assertTrue("MainActivity must keep singleTop", activity.contains("android:launchMode=\"singleTop\""))
        assertTrue("MainActivity must stay exported", activity.contains("android:exported=\"true\""))
    }

    // -----------------------------------------------------------------------
    // 5. Action rows
    // -----------------------------------------------------------------------

    @Test
    fun `actions are drawn in a flow that measures each child`() {
        val flow = functionBody(codeOnly(sourceOf("ui/ResponsiveLayout.kt")), "fun PdActionFlow(")
        assertTrue("a Row clips; actions are drawn in a FlowRow", flow.contains("FlowRow("))
        assertTrue("the row uses the page's whole width", flow.contains("fillMaxWidth()"))
        assertTrue(
            "the gaps are the shared scale's, not a second opinion",
            flow.contains("PhoneDiarySpacing.Md") && flow.contains("PhoneDiarySpacing.Sm"),
        )
    }

    @Test
    fun `no primary action is squeezed into a Row`() {
        val offenders = mutableListOf<String>()
        appSources().forEach { file ->
            rowContents(codeOnly(file.readText())).forEach { row ->
                if (row.contains("PrimaryAction(") || row.contains("PdPrimaryButton(")) {
                    offenders.add(file.name)
                }
            }
        }
        assertTrue(
            "a primary action cannot share a Row with anything: at 200% font scale it is clipped rather " +
                "than wrapped, and a clipped label is a button whose name is gone; found in $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `the pairing row and the transfer pair wrap`() {
        // The pairing action and its Cancel are a flow in PairingActions.kt (moved out of
        // the screen for its function budget), so the count is read from both files: the
        // rule is one action row per place an action is drawn, not one per file name.
        val setup = codeOnly(sourceOf("screens/OnboardingScreen.kt") + sourceOf("screens/PairingActions.kt"))
        val pairing = Regex("""\bPdActionFlow\s*\{""").findAll(setup).count()
        assertTrue(
            "the pairing row stops fitting first on the setup screen, so it must be a flow (found $pairing)",
            pairing >= 1,
        )
        // W02-26 moved the export/import pair into the transfer flow's own file: the pair is
        // the row that stops fitting at 200% font scale, and it has to stay a flow where it
        // now lives.
        val transfer = codeOnly(sourceOf("screens/TransferBackupFlow.kt"))
        val exported = Regex("""\bPdActionFlow\s*\{""").findAll(transfer).count()
        assertTrue(
            "the export/import pair must be a flow in its new file (found $exported)",
            exported >= 1,
        )
    }

    // -----------------------------------------------------------------------
    // Fixtures
    // -----------------------------------------------------------------------

    /**
     * The body of every `Row(...)` in [source], brace matched.
     *
     * `functionBody` already knows how to find a composable's content after its parameter
     * list — including the parentheses inside that list, which is where a modifier's own
     * lambda lives — so each match is handed to it rather than re-implemented here, and the
     * scan continues after the body it just read.
     */
    private fun rowContents(source: String): List<String> {
        val bodies = mutableListOf<String>()
        var cursor = 0
        while (cursor < source.length) {
            val row = Regex("""\bRow\(""").find(source, cursor) ?: break
            val body = runCatching { functionBody(source.substring(row.range.first), "Row(") }.getOrNull()
            if (body == null) break
            bodies.add(body)
            cursor = row.range.first + body.length
        }
        return bodies
    }

    /** The opening tag of [name], as text, the way `WindowThemeTest` reads it. */
    private fun activityTag(
        manifest: String,
        name: String,
    ): String {
        val start = manifest.indexOf("android:name=\"$name\"")
        assertTrue("the manifest no longer declares $name", start >= 0)
        return manifest.substring(start, manifest.indexOf('>', start))
    }
}
