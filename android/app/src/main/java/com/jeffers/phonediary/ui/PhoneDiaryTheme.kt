package com.jeffers.phonediary.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

@Composable
fun PhoneDiaryTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = phoneDiaryColorScheme(dark = darkTheme),
        content = content,
    )
}

internal fun phoneDiaryColorScheme(dark: Boolean): ColorScheme = if (dark) darkColorScheme() else lightColorScheme()
