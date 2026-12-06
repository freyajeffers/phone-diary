package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * The app's window: painted edge to edge, with the system bars' space kept clear.
 *
 * `enableEdgeToEdge()` gives the window the whole screen, which is what lets the warm
 * paper run behind the status bar instead of stopping at a strip of the platform's own
 * colour. The price is that anything drawn at the very top or bottom would sit under a
 * clock or a gesture bar, so the content of every screen is inset once, here, rather than
 * each screen remembering to — and a screen added later inherits the right behaviour by
 * being drawn inside this one.
 */
@Composable
fun AppSurface(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Box(Modifier.safeDrawingPadding()) { content() }
    }
}
