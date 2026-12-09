package com.jeffers.phonediary.screens

// The battery exemption, drawn under the permission banners as the third reason a phone can
// look set up and still record nothing. An OEM battery manager may stop the app while the
// screen is off; the diary then shows a gap it cannot explain, because a paused night and a
// quiet one look identical.

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.jeffers.phonediary.R
import com.jeffers.phonediary.device.BatteryOptimization
import com.jeffers.phonediary.device.OemQuirkCatalog
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdStatusBanner
import com.jeffers.phonediary.ui.PhoneDiarySpacing

/**
 * The battery exemption, as a banner plus this manufacturer's own instructions.
 *
 * A banner rather than a card because it is the same kind of fact as the permission banners
 * above it: the phone is in a state that costs recording. The steps are the manufacturer's,
 * from `assets/oem-quirks.json`, because "open Settings" is not an instruction on a phone with
 * five settings screens called Battery.
 */
@Composable
internal fun BatteryGuidance(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val guidance = remember(context) { OemQuirkCatalog.guidance(context) }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
    ) {
        PdStatusBanner(
            tone = PdBadgeTone.Warn,
            title = stringResource(R.string.battery_guidance_title),
            sentence = stringResource(R.string.battery_guidance_sentence),
            action = {
                PdPrimaryButton(
                    label = stringResource(R.string.battery_guidance_action),
                    onClick = {
                        runCatching { context.startActivity(BatteryOptimization.requestIntent(context)) }
                    },
                )
            },
        )
        Text(
            stringResource(
                R.string.battery_guidance_oem_steps,
                guidance.label,
                guidance.steps.joinToString(" → "),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
