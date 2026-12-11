package com.jeffers.phonediary.ui

import androidx.compose.ui.graphics.toArgb
import com.jeffers.phonediary.moduleResFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The launch window, held to the theme it introduces.
 *
 * The window is painted before Compose runs, so its colour is the first pixel of this app a
 * parent sees — and it is the one surface Kotlin cannot reach. Nothing in Compose reads
 * `android:windowBackground`, and [PhoneDiaryThemeTest] would not notice if it went back to
 * the platform's white sheet: the scheme can be perfect while the cold start flashes in
 * front of it.
 *
 * These tests read the resource files themselves, the way [PhoneDiaryThemeTest] reads
 * `strings.xml`, because JVM unit tests have no resource table: the files are the artifact,
 * and a value that only exists in a build is a value no test can hold to anything.
 */
class WindowThemeTest {
    @Test
    fun `the light window is the paper the light scheme draws on`() {
        assertEquals(
            PhoneDiaryLightColors.background.toArgb(),
            colourValue(WINDOW_BACKGROUND, LIGHT_COLOURS),
        )
    }

    @Test
    fun `the night window is the charcoal the night scheme draws on`() {
        assertEquals(
            PhoneDiaryDarkColors.background.toArgb(),
            colourValue(WINDOW_BACKGROUND, NIGHT_COLOURS),
        )
    }

    @Test
    fun `the window, both system bars and the splash screen are one token`() {
        // The splash screen matters most on Android 12 and later: it, not windowBackground,
        // is what covers the cold start, and a theme that paints only windowBackground still
        // flashes the platform's colour for the first second.
        val attributes =
            listOf(
                "android:windowBackground",
                "android:windowSplashScreenBackground",
                "android:colorBackground",
                "android:statusBarColor",
                "android:navigationBarColor",
            )
        for (path in listOf(LIGHT_STYLE, NIGHT_STYLE)) {
            val items = theme(path)
            for (attribute in attributes) {
                assertEquals("$path: $attribute", "@color/$WINDOW_BACKGROUND", items[attribute])
            }
            // This app themes itself in both directions; the platform's auto-dark would
            // invert a light window into a grey-brown that belongs to neither scheme.
            assertEquals("$path: force dark", "false", items["android:forceDarkAllowed"])
        }
    }

    @Test
    fun `the system bar icons follow the window they sit on`() {
        val light = theme(LIGHT_STYLE)
        assertEquals("light: status bar icons", "true", light["android:windowLightStatusBar"])
        assertEquals("light: navigation icons", "true", light["android:windowLightNavigationBar"])
        val night = theme(NIGHT_STYLE)
        assertEquals("night: status bar icons", "false", night["android:windowLightStatusBar"])
        assertEquals("night: navigation icons", "false", night["android:windowLightNavigationBar"])
    }

    @Test
    fun `neither launch theme spells a colour of its own`() {
        // One token, two qualifiers. A hex here would be a second home for a colour the
        // palette already owns, and the copy the theme test measures would not be this one.
        for (path in listOf(LIGHT_STYLE, NIGHT_STYLE)) {
            assertTrue("$path hardcodes a colour", !resource(path).readText().contains("#"))
        }
    }

    @Test
    fun `the manifest draws the app with this theme and keeps the no-display activity`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "the application must keep @style/PhoneDiaryTheme",
            manifest.contains("android:theme=\"@style/$THEME\""),
        )
        // GetProvisioningModeActivity answers the system's mode question and shows nothing;
        // giving it a window would put a painted surface behind a dialog it does not draw.
        val provisioning = activityTag(manifest, ".admin.GetProvisioningModeActivity")
        assertTrue("the mode question must stay @android:style/Theme.NoDisplay", provisioning.contains("Theme.NoDisplay"))

        // PolicyComplianceActivity is the opposite case, and R12-A1-03 is why: it used to
        // share this theme, which made the child's disclosure — the screen that says what
        // the family can see — invisible. It now inherits the app theme and stays up until it
        // is continued, so a no-display theme there is the bug and not the battery saving.
        val compliance = activityTag(manifest, ".admin.PolicyComplianceActivity")
        assertTrue(
            "the child's disclosure must be visible",
            !compliance.contains("Theme.NoDisplay"),
        )
    }

    private fun activityTag(
        manifest: String,
        name: String,
    ): String {
        val start = manifest.indexOf("android:name=\"$name\"")
        assertTrue("the manifest no longer declares $name", start >= 0)
        return manifest.substring(start, manifest.indexOf('>', start))
    }

    private fun resource(path: String): File {
        val file = moduleResFile("app", path)
        assertTrue("missing resource file: $file", file.isFile)
        return file
    }

    /** The value of `<color name="…">` in a resource file, as ARGB. */
    private fun colourValue(
        name: String,
        path: String,
    ): Int {
        val document = parse(path)
        val colours = document.getElementsByTagName("color")
        for (index in 0 until colours.length) {
            val colour = colours.item(index) as Element
            if (colour.getAttribute("name") == name) return argb(colour.textContent.trim())
        }
        throw AssertionError("$path declares no <color name=\"$name\">")
    }

    /** Every `<item>` of the launch theme, keyed by its android attribute. */
    private fun theme(path: String): Map<String, String> {
        val document = parse(path)
        val styles = document.getElementsByTagName("style")
        for (index in 0 until styles.length) {
            val style = styles.item(index) as Element
            if (style.getAttribute("name") != THEME) continue
            val items = style.getElementsByTagName("item")
            return (0 until items.length).associate { position ->
                val item = items.item(position) as Element
                item.getAttribute("name") to item.textContent.trim()
            }
        }
        throw AssertionError("$path declares no <style name=\"$THEME\">")
    }

    private fun parse(path: String): Element {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        return builder.parse(resource(path)).documentElement
    }

    /** `#RRGGBB` and `#AARRGGBB` are the two forms an Android colour resource may take. */
    private fun argb(text: String): Int {
        val digits = text.removePrefix("#")
        require(digits.length == 6 || digits.length == 8) { "not a hex colour: $text" }
        val opaque = if (digits.length == 6) "FF$digits" else digits
        return opaque.toLong(16).toInt()
    }

    private companion object {
        const val THEME = "PhoneDiaryTheme"
        const val WINDOW_BACKGROUND = "window_background"
        const val LIGHT_COLOURS = "values/colors.xml"
        const val NIGHT_COLOURS = "values-night/colors.xml"
        const val LIGHT_STYLE = "values/styles.xml"
        const val NIGHT_STYLE = "values-night/styles.xml"
    }
}
