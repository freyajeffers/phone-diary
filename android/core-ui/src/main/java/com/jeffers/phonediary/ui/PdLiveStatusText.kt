package com.jeffers.phonediary.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign

/**
 * Inline status copy that TalkBack announces without moving user focus (WCAG 2.2 SC 4.1.3).
 *
 * Used for dynamic status outcomes that appear beside or beneath a triggering control — such as
 * check-in receipts, export notices, pairing state transitions, update verification progress, and
 * QR refusal errors — where a plain [Text] would arrive silently while focus remains on the
 * button or camera view.
 *
 * Defaults to [LiveRegionMode.Polite] so routine status updates wait for a pause in speech;
 * callers pass [LiveRegionMode.Assertive] for immediate error feedback such as a refused QR code.
 */
@Composable
fun PdLiveStatusText(
    text: String,
    modifier: Modifier = Modifier,
    liveRegionMode: LiveRegionMode = LiveRegionMode.Polite,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    color: Color = Color.Unspecified,
    textAlign: TextAlign? = null,
) {
    Text(
        text = text,
        modifier =
            modifier.semantics {
                liveRegion = liveRegionMode
            },
        style = style,
        color = color,
        textAlign = textAlign,
    )
}
