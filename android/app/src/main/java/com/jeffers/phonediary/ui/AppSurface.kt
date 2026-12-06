package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * The app's window: painted edge to edge, with the page drawn inside it.
 *
 * `enableEdgeToEdge()` gives the window the whole screen, which is what lets the warm paper
 * run behind the status bar instead of stopping at a strip of the platform's own colour. The
 * price is that anything drawn at the very top or bottom would sit under a clock or a
 * gesture bar, so the content of every screen is inset once, centrally, rather than each
 * screen remembering to — and a screen added later inherits the right behaviour by being
 * drawn inside this one.
 *
 * The layout itself is [PdResponsiveFrame]: the insets, and the 600dp reading column that
 * keeps a tablet from stretching a phone screen across it. This composable is the paint —
 * the surface colour that fills the window and the frame on top of it — so a screen has one
 * entry point to be drawn through rather than two to keep in step.
 */
@Composable
fun AppSurface(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        PdResponsiveFrame(content = content)
    }
}
