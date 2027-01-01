package com.jeffers.phonediary.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.jeffers.phonediary.db.StorageState
import com.jeffers.phonediary.security.LocalSecurityStatus
import com.jeffers.phonediary.ui.BulletLine
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Plain-language summary of the live-verified Android protections active on this phone.
 *
 * Reads the initial in-memory state immediately and refreshes the live Android Keystore
 * hardware-backing level off the main thread so the UI never blocks on Keystore IPC.
 */
@Composable
fun LocalProtectionCard(mode: LocalSecurityStatus.DisplayMode) {
    val appContext = LocalContext.current.applicationContext
    var status by remember(appContext) { mutableStateOf(LocalSecurityStatus.initial(appContext)) }

    LaunchedEffect(appContext) {
        status = withContext(Dispatchers.IO) { LocalSecurityStatus.inspect(appContext) }
    }

    val includeManualExportGuidance = mode == LocalSecurityStatus.DisplayMode.Settings
    PdCard(title = "How this phone protects its diary") {
        BulletLine(status.encryptionLine())
        BulletLine(status.hardwareKeyLine())
        BulletLine(status.backupLine(includeManualExportGuidance = includeManualExportGuidance))
        BulletLine(status.transportLine())
        if (status.storageState == StorageState.CORRUPTED_OR_WIPED) {
            PdCalloutBox(
                sentence =
                    "Local storage failed closed because its hardware key could not be unwrapped. " +
                        "Synced server records are unaffected.",
                tone = PdBadgeTone.Bad,
            )
        }
    }
}

/**
 * Brief plain-language notice displayed on screens where `FLAG_SECURE` and recents hiding are
 * active so families know why screenshots are blocked there.
 */
@Composable
fun ScreenshotProtectionNotice(sentence: String) {
    PdCalloutBox(
        sentence = sentence,
        tone = PdBadgeTone.Neutral,
    )
}
