package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics

/**
 * A guarded action control for asynchronous operations.
 *
 * Disables concurrent taps while [busy] is true or [enabled] is false, preserves the 48dp
 * minimum touch target across all three [style] variants, and renders an inline spinner
 * cleared from the semantics tree so screen readers announce only the action label.
 */
@Composable
fun AsyncActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: AsyncActionStyle = AsyncActionStyle.Primary,
    busy: Boolean = false,
    busyLabel: String? = null,
    enabled: Boolean = true,
) {
    val displayLabel = if (busy && busyLabel != null) busyLabel else label
    val isInteractive = enabled && !busy
    when (style) {
        AsyncActionStyle.Primary ->
            PdPrimaryButton(
                label = displayLabel,
                modifier = modifier,
                enabled = enabled,
                loading = busy,
                onClick = onClick,
            )
        AsyncActionStyle.Secondary ->
            OutlinedButton(
                onClick = onClick,
                modifier = modifier.minimumTouchTarget(),
                enabled = isInteractive,
                colors =
                    ButtonDefaults.outlinedButtonColors(
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                border = ButtonDefaults.outlinedButtonBorder(enabled = isInteractive),
            ) {
                AsyncButtonLabel(label = displayLabel, busy = busy)
            }
        AsyncActionStyle.Text ->
            TextButton(
                onClick = onClick,
                modifier = modifier.minimumTouchTarget(),
                enabled = isInteractive,
                colors =
                    ButtonDefaults.textButtonColors(
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
            ) {
                AsyncButtonLabel(label = displayLabel, busy = busy)
            }
    }
}

@Composable
private fun AsyncButtonLabel(
    label: String,
    busy: Boolean,
) {
    if (busy) {
        CircularProgressIndicator(
            modifier =
                Modifier
                    .size(PdComponentMetrics.SpinnerSize)
                    .clearAndSetSemantics {},
            color = LocalContentColor.current,
            strokeWidth = PdComponentMetrics.SpinnerStroke,
        )
        Spacer(Modifier.width(PhoneDiarySpacing.Sm))
    }
    Text(label)
}
