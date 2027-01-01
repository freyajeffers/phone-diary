package com.jeffers.phonediary.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Wraps an inline overlay or full-screen flow so system Back is always intercepted consistently
 * through [BackHandler].
 */
@Composable
fun PdOverlayScaffold(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    backEnabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    BackHandler(enabled = backEnabled, onBack = onBack)
    Box(modifier = modifier, content = content)
}
