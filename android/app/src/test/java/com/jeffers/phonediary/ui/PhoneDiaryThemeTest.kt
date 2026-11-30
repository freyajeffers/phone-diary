package com.jeffers.phonediary.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneDiaryThemeTest {
    @Test
    fun `dark mode selects the dark color scheme`() {
        assertEquals(darkColorScheme().surface, phoneDiaryColorScheme(dark = true).surface)
    }

    @Test
    fun `light mode selects the light color scheme`() {
        assertEquals(lightColorScheme().surface, phoneDiaryColorScheme(dark = false).surface)
    }
}
