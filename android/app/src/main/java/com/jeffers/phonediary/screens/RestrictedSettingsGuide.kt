package com.jeffers.phonediary.screens

// The three taps Android hides in App info, and the card that shows them.
//
// Android 13 greys out the Accessibility and Notification-access switches for any app the
// Play Store did not install, and F-Droid is how this app is distributed. The platform says
// nothing about why: the toggle simply does not move. This card is the sentence the phone
// does not have, drawn under the permission banner it unblocks, and it removes itself as
// soon as either grant lands.

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.jeffers.phonediary.R
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton

/**
 * The three steps, as data.
 *
 * The menu item is worded by Android, not by this app, and it is the only way to un-grey the
 * switch on a sideloaded install. Kept as a value so the card that draws it and the test that
 * counts it cannot disagree.
 */
internal object RestrictedSettingsGuide {
    val STEPS =
        listOf(
            "Open App info for Phone Diary.",
            "Tap the three-dot menu (⋮) in the top-right corner.",
            "Choose “Allow restricted settings”, then come back and turn the switch on.",
        )
}

/**
 * Shown under the permission banner while a grant is missing on a non-Play install.
 *
 * It is a card rather than another banner because it is instructions, not a condition, and it
 * carries the one control that reaches the screen the steps describe. Its own sentence is
 * conditional — "if the switch is greyed out" — because the platform has no query for
 * "restricted settings already allowed", and a guide that claims a problem is still there
 * after it was fixed is a guide people stop reading.
 */
@Composable
internal fun RestrictedSettingsGuideCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    PdCard(modifier = modifier, title = stringResource(R.string.restricted_settings_title)) {
        Text(
            stringResource(R.string.restricted_settings_intro),
            style = MaterialTheme.typography.bodySmall,
        )
        RestrictedSettingsGuide.STEPS.forEachIndexed { index, step ->
            Text(
                stringResource(R.string.restricted_settings_step, index + 1, step),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        PdActionFlow {
            PdPrimaryButton(
                label = stringResource(R.string.restricted_settings_action),
                onClick = { openAppInfo(context) },
            )
        }
        Text(
            stringResource(R.string.restricted_settings_note),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * App info for this package.
 *
 * `ACTION_APPLICATION_DETAILS_SETTINGS` without a package opens the list of every app, which
 * turns three taps into a hunt; the `package:` data is what makes the button do what its
 * label says.
 */
private fun openAppInfo(context: Context) {
    val intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${context.packageName}"))
    runCatching { context.startActivity(intent) }
}
