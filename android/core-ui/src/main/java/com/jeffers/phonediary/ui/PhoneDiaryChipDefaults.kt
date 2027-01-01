package com.jeffers.phonediary.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableChipColors
import androidx.compose.runtime.Composable

/**
 * High-contrast colours for shared [androidx.compose.material3.FilterChip] controls.
 *
 * Material 3's default selected filter chip fills with `secondaryContainer`, whose contrast
 * against `surfaceBright` and `surface` falls below WCAG 2.2 SC 1.4.11 (3:1). Using
 * `primary` for the selected container and `onPrimary` for its label and icons clears both
 * SC 1.4.11 and SC 1.4.3 across all five appearance modes.
 */
@Composable
fun pdFilterChipColors(): SelectableChipColors =
    FilterChipDefaults.filterChipColors(
        selectedContainerColor = MaterialTheme.colorScheme.primary,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
        selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary,
        selectedTrailingIconColor = MaterialTheme.colorScheme.onPrimary,
    )

/**
 * High-contrast border for shared [androidx.compose.material3.FilterChip] controls.
 *
 * Material 3's default unselected chip border uses `outlineVariant`, which falls below
 * WCAG 2.2 SC 1.4.11 (3:1) against `surface` and `surfaceBright`. Drawing the unselected
 * border in `outline` keeps every interactive chip boundary legible in all five modes.
 */
@Composable
fun pdFilterChipBorder(
    enabled: Boolean,
    selected: Boolean,
): BorderStroke =
    FilterChipDefaults.filterChipBorder(
        enabled = enabled,
        selected = selected,
        borderColor = MaterialTheme.colorScheme.outline,
        selectedBorderColor = MaterialTheme.colorScheme.primary,
        borderWidth = PhoneDiarySpacing.Hairline,
        selectedBorderWidth = PhoneDiarySpacing.Hairline,
    )
