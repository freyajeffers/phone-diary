package com.jeffers.phonediary.screens

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.jeffers.phonediary.ui.BulletLine
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.TextAction

internal const val LOCAL_PROTECTION_TITLE = "How this phone protects your diary"

internal const val LOCAL_PROTECTION_SUMMARY =
    "Your diary is encrypted on this phone, kept out of Android backups, and screenshots are blocked."

internal const val LOCAL_PROTECTION_SHOW_LABEL = "Show details"
internal const val LOCAL_PROTECTION_HIDE_LABEL = "Hide details"

internal val LOCAL_PROTECTION_BULLETS =
    listOf(
        "Encrypted local database: your diary is stored in an encrypted SQLCipher database with " +
            "secure delete turned on, so deleted entries are overwritten rather than left behind.",
        "Hardware-locked keys: the encryption key is wrapped by this phone's Android Keystore " +
            "hardware (StrongBox security chip required in release builds) and never leaves the device.",
        "No Android cloud backup or cable transfer: automatic cloud backups and phone-to-phone " +
            "cable transfers are disabled so your diary and keys stay on this phone. To move to a " +
            "new phone, use the manual .pdb export in Settings.",
        "HTTPS-only connections: the app connects to your family's server over encrypted HTTPS " +
            "only and trusts only built-in system certificates.",
        "Screenshots and recents previews blocked: Android blocks screenshots and hides this app " +
            "in the recent apps switcher on every screen to protect your privacy and codes.",
    )

internal const val LOCAL_PROTECTION_PROOF_GUIDANCE =
    "Need to share or save this phone's status? Open the Recorded tab and tap \"Save my proof\" " +
        "to export a verifiable JSON file instead of taking a screenshot."

/**
 * Collapsible plain-language explanation of the local Android safeguards enforced by this app.
 *
 * Kept collapsed by default so onboarding consent and Settings navigation stay compact at 200%
 * font scale, while giving families one-tap access to how local encryption, hardware keys,
 * backup exclusions, HTTPS transport, and app-wide screenshot blocking work.
 */
@Composable
internal fun LocalProtectionCard(
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    PdCard(title = LOCAL_PROTECTION_TITLE, modifier = modifier) {
        Text(
            text = LOCAL_PROTECTION_SUMMARY,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextAction(
            label = if (expanded) LOCAL_PROTECTION_HIDE_LABEL else LOCAL_PROTECTION_SHOW_LABEL,
            modifier =
                Modifier.semantics {
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                },
            onClick = { expanded = !expanded },
        )
        if (expanded) {
            LOCAL_PROTECTION_BULLETS.forEach { bullet ->
                BulletLine(bullet)
            }
            PdCalloutBox(
                sentence = LOCAL_PROTECTION_PROOF_GUIDANCE,
                tone = PdBadgeTone.Neutral,
            )
        }
    }
}
