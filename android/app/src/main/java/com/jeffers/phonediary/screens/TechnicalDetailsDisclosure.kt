package com.jeffers.phonediary.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.minimumTouchTarget

/**
 * Reusable collapsible container for exact cryptographic values, identifiers, and diagnostic
 * details. Keeps primary family-facing copy free of jargon while preserving exact evidence one
 * tap away.
 */
@Composable
fun TechnicalDetailsDisclosure(
    title: String = "Technical details",
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    TechnicalDetailsDisclosure(
        title = title,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = modifier,
        content = content,
    )
}

/** Controlled variant of [TechnicalDetailsDisclosure] for callers that own the expanded state. */
@Composable
fun TechnicalDetailsDisclosure(
    title: String = "Technical details",
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
    ) {
        TextButton(
            onClick = onToggle,
            modifier =
                Modifier
                    .minimumTouchTarget()
                    .semantics {
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                    },
        ) {
            Text(if (expanded) "Hide ${title.lowercase()}" else "Show ${title.lowercase()}")
        }
        if (expanded) {
            Column(
                verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
                content = content,
            )
        }
    }
}
