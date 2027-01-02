package com.jeffers.phonediary.ui

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview

/*
 * Previews for the onboarding accessibility primitives.
 *
 * A primitive nobody has looked at is a primitive nobody has checked, and the three things
 * this file exists to fix all become visible in the preview pane rather than on a handset:
 * a heading that is only bold, a fact split into three stops, and a control narrower than a
 * finger. Each is drawn on its own and once inside a real card, in light, in dark and at
 * 200% type — the last because a layout that fits at 130% is not one that fits at 200%.
 *
 * The previews are private and live here rather than beside the primitives: they are
 * authoring aids, and keeping them out of [SummaryBlock]'s file is what leaves that file at
 * its API surface and its runtime behaviour unchanged.
 */

/** The card as the setup screen draws it: heading, bullets, one summary, then its verbs. */
@Composable
private fun CardContent() {
    PdCard(title = "What is recorded") {
        BulletLine("The app can see which apps are in the foreground.")
        BulletLine("It can see how long you have used them.")
        PdSummaryCard(
            speech =
                summarySpeech(
                    "Usage access",
                    "Which apps are in the foreground and for how long.",
                    "Not enabled.",
                ),
            announce = true,
        ) {
            Text("Usage access", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Which apps are in the foreground and for how long.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Not enabled.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        PrimaryAction("Turn on usage access") { }
        TextAction("How pairing works") { }
    }
}

/** One fact, heard as one stop, in the state a permission flips between. */
@Composable
private fun SummaryContent() {
    PdSummaryCard(
        speech = summarySpeech("App usage", "Which apps are in the foreground and for how long.", "Not enabled."),
        announce = true,
    ) {
        Text("App usage", style = MaterialTheme.typography.bodyLarge)
        Text(
            "Which apps are in the foreground and for how long.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Not enabled.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Preview(name = "Onboarding card, light", showBackground = true)
@Composable
private fun OnboardingCardLight() = PhoneDiaryTheme(PhoneDiaryThemeMode.Light) { CardContent() }

@Preview(
    name = "Onboarding card, dark",
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    showBackground = true,
)
@Composable
private fun OnboardingCardDark() = PhoneDiaryTheme(PhoneDiaryThemeMode.Dark) { CardContent() }

@Preview(name = "Onboarding card, 200% font", fontScale = 2f, showBackground = true)
@Composable
private fun OnboardingCardLargeFont() = PhoneDiaryTheme(PhoneDiaryThemeMode.Light) { CardContent() }

@Preview(name = "Summary block, light", showBackground = true)
@Composable
private fun SummaryLight() = PhoneDiaryTheme(PhoneDiaryThemeMode.Light) { SummaryContent() }

@Preview(
    name = "Summary block, dark",
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    showBackground = true,
)
@Composable
private fun SummaryDark() = PhoneDiaryTheme(PhoneDiaryThemeMode.Dark) { SummaryContent() }

@Preview(name = "Summary block, 200% font", fontScale = 2f, showBackground = true)
@Composable
private fun SummaryLargeFont() = PhoneDiaryTheme(PhoneDiaryThemeMode.Light) { SummaryContent() }

/** The two weights of action, on the floor, side by side at the width a phone gives. */
@Preview(name = "Primary and quiet actions, light", showBackground = true)
@Composable
private fun ActionsLight() {
    PhoneDiaryTheme(PhoneDiaryThemeMode.Light) {
        Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm)) {
            PrimaryAction("Turn on usage access") { }
            TextAction("How pairing works") { }
        }
    }
}
