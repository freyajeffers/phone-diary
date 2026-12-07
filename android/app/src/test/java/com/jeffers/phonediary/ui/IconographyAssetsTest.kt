package com.jeffers.phonediary.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.jeffers.phonediary.moduleResFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * The twenty-one vector assets, and the colours they are allowed to name.
 *
 * The drawings live in `portal/src/lib` and `tools/gen-icon-assets.mjs` writes the
 * Android files from them, so the geometry is checked where it is generated. What is
 * checked here is the part that only exists on this side:
 *
 * 1. all 21 files are here, with the viewport the drawing declares;
 * 2. an icon is a monochrome mask — one placeholder ink, no design colour, no theme
 *    attribute — so every consumer tints it and no icon is stuck in light mode;
 * 3. an illustration names only the five `pd_ill_*` roles, and those five resources
 *    carry `PhoneDiaryPalette`'s own values in both `values/` and `values-night/`.
 *    That last part is what stops a retuned palette from leaving the artwork behind:
 *    the drawings are the one visual asset a theme cannot compute.
 */
class IconographyAssetsTest {
    @Test
    fun `all sixteen icons and five illustrations are on disk`() {
        val drawable = moduleResFile("core-ui", "drawable")
        ICON_NAMES.forEach { name ->
            assertTrue("ic_pd_$name.xml is missing", File(drawable, "ic_pd_$name.xml").isFile)
        }
        ILLUSTRATION_NAMES.forEach { name ->
            assertTrue("ill_pd_$name.xml is missing", File(drawable, "ill_pd_$name.xml").isFile)
        }
        // The kit is exactly these drawings: a twenty-second vector would be one no test
        // and no generated file knows about.
        val icons = drawable.listFiles { file -> file.name.startsWith("ic_pd_") }.orEmpty()
        val illustrations = drawable.listFiles { file -> file.name.startsWith("ill_pd_") }.orEmpty()
        assertEquals(16, icons.size)
        assertEquals(5, illustrations.size)
    }

    @Test
    fun `an icon is a tintable mask on the twenty-four grid`() {
        ICON_NAMES.forEach { name ->
            val xml = moduleResFile("core-ui", "drawable/ic_pd_$name.xml").readText()
            assertTrue("$name width", xml.contains("""android:width="24dp""""))
            assertTrue("$name height", xml.contains("""android:height="24dp""""))
            assertTrue("$name viewport", xml.contains("""android:viewportWidth="24""""))
            assertTrue("$name stroke", xml.contains("""android:strokeWidth="1.75""""))
            assertTrue("$name round caps", xml.contains("""android:strokeLineCap="round""""))
            assertTrue("$name round joins", xml.contains("""android:strokeLineJoin="round""""))
            assertTrue("$name is one placeholder ink", xml.contains(ICON_MASK))
            assertTrue("$name names no design colour", !xml.contains("@color/"))
            assertTrue("$name names no theme attribute", !xml.contains("?attr/"))
            assertTrue("$name references nothing external", !xml.contains("href="))
        }
    }

    @Test
    fun `an illustration names only the five artwork roles`() {
        val allowed =
            ILLUSTRATION_ROLES.map { role -> "@color/pd_ill_${role.replace('-', '_')}" }.toSet()
        ILLUSTRATION_NAMES.forEach { name ->
            val xml = moduleResFile("core-ui", "drawable/ill_pd_$name.xml").readText()
            assertTrue("$name viewport width", xml.contains("""android:viewportWidth="160""""))
            assertTrue("$name viewport height", xml.contains("""android:viewportHeight="120""""))
            Regex("""android:(?:fill|stroke)Color="([^"]+)"""").findAll(xml).forEach { match ->
                val value = match.groupValues[1]
                if (value == "@android:color/transparent") return@forEach
                assertTrue("$name uses $value, which is not an artwork role", value in allowed)
            }
            assertTrue("$name references nothing external", !xml.contains("href="))
        }
    }

    @Test
    fun `the artwork resources carry the palette's own values in both modes`() {
        assertArtworkMatchesPalette(moduleResFile("core-ui", "values/colors.xml"), PhoneDiaryPalette.Light)
        assertArtworkMatchesPalette(moduleResFile("core-ui", "values-night/colors.xml"), PhoneDiaryPalette.Dark)
    }

    @Test
    fun `parchmentDeep is a real role, not a value a drawable invented`() {
        // Compile-enforced on the interface, asserted here because it is the one artwork
        // colour that is not a Material role: if a mode stopped implementing it, the
        // illustration would still compile against a literal and nobody would notice.
        val modes = PhoneDiaryThemeMode.entries.map { mode -> phoneDiaryTokens(mode).parchmentDeep }
        assertEquals("five modes", 5, modes.size)
        assertTrue("light and dark are different colours", modes[0] != modes[1])
        assertTrue("no mode leaves artwork on a transparent black", modes.none { it == Color.Transparent })
    }

    // -----------------------------------------------------------------------

    private fun assertArtworkMatchesPalette(
        file: File,
        palette: PhoneDiaryModeColors,
    ) {
        val xml = file.readText()
        val expected =
            mapOf(
                "pd_ill_parchment" to palette.tertiaryContainer,
                "pd_ill_parchment_deep" to palette.parchmentDeep,
                "pd_ill_sage" to palette.primary,
                "pd_ill_sage_soft" to palette.primaryContainer,
                "pd_ill_line" to palette.outlineVariant,
            )
        expected.forEach { (name, color) ->
            val declared = colorOf(xml, name)
            assertEquals("${file.path}/$name", argb(color), declared)
        }
    }

    private fun colorOf(
        xml: String,
        name: String,
    ): Int {
        val hex = Regex("""<color name="$name">#([0-9A-Fa-f]{6})</color>""").find(xml)?.groupValues?.get(1)
        requireNotNull(hex) { "no $name in the colour resources" }
        return ("ff$hex").lowercase(Locale.ROOT).toLong(16).toInt()
    }

    private fun argb(color: Color): Int = color.toArgb()

    private companion object {
        /** The placeholder the generated icons are stroked in; every consumer tints it. */
        const val ICON_MASK = """android:strokeColor="#FFFFFFFF""""

        val ICON_NAMES =
            listOf(
                "alert",
                "backup",
                "check",
                "clock",
                "cross",
                "hourglass",
                "key",
                "lock",
                "moon",
                "pause",
                "phone",
                "pin",
                "refresh",
                "restore",
                "search",
                "shield",
            )

        val ILLUSTRATION_NAMES =
            listOf("no_devices", "no_matches", "no_requests", "quiet_day", "waiting_sync")

        val ILLUSTRATION_ROLES = listOf("parchment", "parchment-deep", "sage", "sage-soft", "line")
    }
}
