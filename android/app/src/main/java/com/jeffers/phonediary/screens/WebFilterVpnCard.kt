package com.jeffers.phonediary.screens

import android.app.Activity
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.jeffers.phonediary.dns.WebFilterCoordinator
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.SectionHeading

/**
 * Settings card shown on non-Device-Owner installs when the parent has enabled `web_filter`
 * and Android requires explicit VPN permission consent.
 *
 * Explains clearly before launching the system dialog that Phone Diary uses a local-only
 * DNS VPN on this phone — only domain lookups are checked, and HTTPS traffic is never
 * decrypted or routed through any proxy.
 */
@Composable
internal fun WebFilterVpnCard() {
    val context = LocalContext.current
    var needsConsent by remember { mutableStateOf(WebFilterCoordinator.needsVpnConsent(context)) }
    if (!needsConsent) return

    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                WebFilterCoordinator.startOrReload(context)
                needsConsent = false
            }
        }

    PdCard {
        Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.sm)) {
            SectionHeading(title = "Website filter VPN permission")
            Text(
                text =
                    "Your family turned on website domain and category filtering. Android requires " +
                        "a local VPN permission so Phone Diary can check website addresses (DNS " +
                        "lookups only) on this phone. HTTPS traffic is never decrypted or sent " +
                        "through a proxy.",
                style = MaterialTheme.typography.bodyMedium,
            )
            PrimaryAction(
                label = "Allow local DNS filter",
                onClick = {
                    val prepareIntent = VpnService.prepare(context)
                    if (prepareIntent != null) {
                        launcher.launch(prepareIntent)
                    } else {
                        WebFilterCoordinator.startOrReload(context)
                        needsConsent = false
                    }
                },
            )
        }
    }
}
