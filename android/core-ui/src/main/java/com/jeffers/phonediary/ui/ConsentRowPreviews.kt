package com.jeffers.phonediary.ui

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview

/*
 * Previews for one collection category as the consent screen draws it.
 *
 * The card the settings screen uses is the one whose sentence can change while the reader
 * is elsewhere — the status arrives from the server — so it gets its own matrix rather
 * than being folded into the onboarding card: a card that is mostly standing copy and a
 * card that announces a new state are not the same preview.
 *
 * The same three modes as the onboarding matrix — light, dark and 200% type — because a
 * layout that fits at 130% is not one that fits at 200%.
 */

/** One collection category: the merged sentence, its tick, and its one forward action. */
@Composable
private fun ConsentRowContent() {
    PdConsentCard(
        title = "App usage",
        body = "Which apps are in the foreground and for how long.",
        status = "Not enabled.",
        actionLabel = "Enable collection",
        onAction = { },
    )
}

@Preview(name = "Consent row, light", showBackground = true)
@Composable
private fun ConsentRowLight() = PhoneDiaryTheme(PhoneDiaryThemeMode.Light) { ConsentRowContent() }

@Preview(
    name = "Consent row, dark",
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    showBackground = true,
)
@Composable
private fun ConsentRowDark() = PhoneDiaryTheme(PhoneDiaryThemeMode.Dark) { ConsentRowContent() }

@Preview(name = "Consent row, 200% font", fontScale = 2f, showBackground = true)
@Composable
private fun ConsentRowLargeFont() = PhoneDiaryTheme(PhoneDiaryThemeMode.Light) { ConsentRowContent() }
