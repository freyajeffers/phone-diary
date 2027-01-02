package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription

/**
 * The duration presets a child can pick from, as chips that wrap and carry the 48dp floor.
 *
 * Uses the same [FlowRow] + [FilterChip] + [minimumTouchTarget] + check-mark + `stateDescription`
 * contract as [PdReasonChipGroup] so every chip survives 200% font scale and colour-blindness.
 */
@Composable
fun PdDurationChipGroup(
    options: List<Int>,
    selected: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
    ) {
        options.forEach { minutes ->
            val isSelected = selected == minutes
            FilterChip(
                selected = isSelected,
                onClick = { onSelect(minutes) },
                label = { Text("$minutes min") },
                leadingIcon =
                    if (isSelected) {
                        {
                            Icon(
                                painter = painterResource(R.drawable.ic_pd_check),
                                contentDescription = null,
                                modifier = Modifier.size(PdComponentMetrics.GlyphSize),
                            )
                        }
                    } else {
                        null
                    },
                enabled = enabled,
                modifier =
                    Modifier
                        .minimumTouchTarget()
                        .semantics {
                            stateDescription = if (isSelected) "Selected" else "Not selected"
                        },
            )
        }
    }
}
