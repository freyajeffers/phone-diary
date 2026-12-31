package com.jeffers.phonediary.ui

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Keeps the Portal Playwright dimensions and the Android Roborazzi dimensions on one contract.
 *
 * The JSON is the repository-level source at `contracts/visual-matrix.json`; Gradle exposes that
 * directory as test resources rather than copying the file into an Android-only fixture. A
 * dimension change must therefore update one file and make both surfaces' tests explain the
 * intentional change.
 */
class SharedVisualMatrixContractTest {
    @Test
    fun `contract names every Android theme and breakpoint representative`() {
        val resource = javaClass.getResourceAsStream("/visual-matrix.json")
        assertNotNull("contracts/visual-matrix.json must be on the Android test classpath", resource)
        val contract =
            resource!!.bufferedReader().use { reader ->
                Json.decodeFromString<VisualMatrixContract>(reader.readText())
            }

        assertEquals(1, contract.version)
        assertEquals(
            PhoneDiaryThemeMode.entries.map { it.id },
            contract.themes.map { it.id },
        )
        assertEquals(
            listOf("Light", "Dark", "Oled", "HighContrastLight", "HighContrastDark"),
            contract.themes.map { it.androidMode },
        )
        assertEquals(
            listOf("compact", "medium", "expanded"),
            contract.viewports.map { it.id },
        )
        assertEquals(listOf(320, 600, 1024), contract.viewports.map { it.width })
        assertEquals(listOf(640, 960, 800), contract.viewports.map { it.height })
        assertEquals(
            listOf("COMPACT", "MEDIUM", "EXPANDED"),
            contract.viewports.map { it.androidWindowSizeClass },
        )
        assertEquals(listOf(1, 2), contract.fontScales)
    }

    @Serializable
    private data class VisualMatrixContract(
        val version: Int,
        val themes: List<VisualTheme>,
        val viewports: List<VisualViewport>,
        val fontScales: List<Int>,
    )

    @Serializable
    private data class VisualTheme(
        val id: String,
        val androidMode: String,
    )

    @Serializable
    private data class VisualViewport(
        val id: String,
        val width: Int,
        val height: Int,
        val androidWindowSizeClass: String,
    )
}
