package com.jeffers.phonediary.screens

// Offline-readable Privacy, Security, and Honest Limits notice in the About tab.
//
// Mirrors LicenceScreen's offline card and scrollable tabbed dialog pattern so both
// parents and children can read what is recorded, what is never recorded, how family
// records are protected, and what software alone cannot prove — directly from local APK
// string resources, with no WebView and no network connection required.

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.R
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.minimumTouchTarget

/**
 * "Privacy & security" — an offline card beside [LicenceCard] in the About tab.
 *
 * All disclosure copy is bundled in localized Android string resources so a child or
 * parent can inspect privacy rules, security protections, and honest limits without any
 * network connection or WebView.
 */
@Composable
internal fun PrivacySecurityCard(modifier: Modifier = Modifier) {
    val dialogOpen = rememberDialogOpenState()
    PdCard(modifier = modifier, title = stringResource(R.string.privacy_security_title)) {
        Text(
            stringResource(R.string.privacy_security_sentence),
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(PhoneDiarySpacing.Sm))
        PdPrimaryButton(
            label = stringResource(R.string.privacy_security_open),
            onClick = { dialogOpen.show() },
        )
    }
    if (dialogOpen.isOpen) {
        PrivacySecurityDialog(onDismiss = { dialogOpen.dismiss() })
    }
}

/**
 * Scrollable, tabbed offline disclosure dialog with Privacy, Security, and Honest limits tabs.
 */
@Composable
private fun PrivacySecurityDialog(onDismiss: () -> Unit) {
    val closeLabel = stringResource(R.string.privacy_security_close)
    var selectedTab by remember { mutableIntStateOf(0) }
    val scrollState = rememberScrollState()
    LaunchedEffect(selectedTab) { scrollState.scrollTo(0) }

    val activeText =
        when (selectedTab) {
            0 -> stringResource(R.string.privacy_security_privacy_body)
            1 -> stringResource(R.string.privacy_security_security_body)
            else -> stringResource(R.string.privacy_security_limits_body)
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = secureDialogProperties(),
        title = { Text(stringResource(R.string.privacy_security_dialog_title)) },
        text = {
            SecureDialogWindow()
            Column {
                PrivacySecurityTabStrip(
                    selectedTab = selectedTab,
                    onSelect = { selectedTab = it },
                )
                Spacer(Modifier.height(PhoneDiarySpacing.Sm))
                Column(
                    modifier =
                        Modifier
                            .heightIn(max = 380.dp)
                            .verticalScroll(scrollState),
                ) {
                    Text(
                        text = activeText,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(closeLabel) }
        },
    )
}

@Composable
private fun PrivacySecurityTabStrip(
    selectedTab: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabs =
        listOf(
            stringResource(R.string.privacy_security_tab_privacy),
            stringResource(R.string.privacy_security_tab_security),
            stringResource(R.string.privacy_security_tab_limits),
        )
    FlowRow(
        modifier = modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
    ) {
        tabs.forEachIndexed { index, label ->
            val isSelected = index == selectedTab
            val tabTarget =
                Modifier
                    .minimumTouchTarget()
                    .selectable(selected = isSelected, role = Role.Tab, onClick = { onSelect(index) })
                    .padding(horizontal = PhoneDiarySpacing.Md, vertical = PhoneDiarySpacing.Sm)
            Text(
                text = label,
                modifier = tabTarget,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                textDecoration = if (isSelected) TextDecoration.Underline else null,
                color =
                    if (isSelected) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
        }
    }
}
