package com.jeffers.phonediary.screens

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.jeffers.phonediary.R
import com.jeffers.phonediary.ui.AppearanceOption
import com.jeffers.phonediary.ui.AppearancePreferences
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.minimumTouchTarget
import com.jeffers.phonediary.ui.rememberAppearanceStoredId

/**
 * Device-local appearance selector in Settings.
 *
 * Lets any Android 13+ user choose System (following light, dark, and Android 14+ contrast),
 * High Contrast (`HcDark` or `HcLight` matching system dark mode), or OLED (`Oled`).
 */
@Composable
internal fun AppearanceCard() {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val storedId = rememberAppearanceStoredId()
    val selectedOption = AppearancePreferences.optionFor(storedId)

    PdCard(title = stringResource(R.string.appearance_title)) {
        Text(
            text = stringResource(R.string.appearance_sentence),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
        ) {
            AppearanceOptionRow(
                title = stringResource(R.string.appearance_option_system),
                description = stringResource(R.string.appearance_option_system_desc),
                selected = selectedOption == AppearanceOption.System,
                onSelect = {
                    AppearancePreferences.writeMode(
                        context,
                        AppearancePreferences.modeFor(AppearanceOption.System, dark = dark),
                    )
                },
            )
            AppearanceOptionRow(
                title = stringResource(R.string.appearance_option_high_contrast),
                description = stringResource(R.string.appearance_option_high_contrast_desc),
                selected = selectedOption == AppearanceOption.HighContrast,
                onSelect = {
                    AppearancePreferences.writeMode(
                        context,
                        AppearancePreferences.modeFor(AppearanceOption.HighContrast, dark = dark),
                    )
                },
            )
            AppearanceOptionRow(
                title = stringResource(R.string.appearance_option_oled),
                description = stringResource(R.string.appearance_option_oled_desc),
                selected = selectedOption == AppearanceOption.Oled,
                onSelect = {
                    AppearancePreferences.writeMode(
                        context,
                        AppearancePreferences.modeFor(AppearanceOption.Oled, dark = dark),
                    )
                },
            )
        }
    }
}

@Composable
private fun AppearanceOptionRow(
    title: String,
    description: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .minimumTouchTarget()
                .selectable(
                    selected = selected,
                    onClick = onSelect,
                    role = Role.RadioButton,
                ).padding(vertical = PhoneDiarySpacing.Xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
