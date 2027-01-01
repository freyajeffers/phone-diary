package com.jeffers.phonediary.screens

// The privacy notice, security protections, and honest limits bundled inside the APK.
//
// Generated from docs/trust-docs.md into res/raw/trust_notice.txt (and res/raw-es/trust_notice.txt
// for Spanish) by tools/gen-trust-docs.mjs. Read off the main thread so the child can inspect what
// is recorded and where verification stops without network access.

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.R
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "Privacy & Security" — offline-readable notice card displayed beside [LicenceCard] in About.
 */
@Composable
internal fun TrustNoticeCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val noticeOpen = rememberDialogOpenState()
    val open = noticeOpen.isOpen
    val trustNotice by produceState<String?>(initialValue = null, key1 = open) {
        if (open) {
            value = withContext(Dispatchers.IO) { readTrustNoticeText(context) }
        }
    }
    PdCard(modifier = modifier, title = stringResource(R.string.trust_notice_title)) {
        Text(
            stringResource(R.string.trust_notice_sentence),
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(PhoneDiarySpacing.Sm))
        PdPrimaryButton(
            label = stringResource(R.string.trust_notice_open),
            onClick = { noticeOpen.show() },
        )
    }
    if (open) {
        TrustNoticeDialog(
            notice = trustNotice,
            onDismiss = { noticeOpen.dismiss() },
        )
    }
}

@Composable
private fun TrustNoticeDialog(
    notice: String?,
    onDismiss: () -> Unit,
) {
    val closeLabel = stringResource(R.string.trust_notice_close)
    val scrollState = rememberScrollState()

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = secureDialogProperties(),
        title = { Text(stringResource(R.string.trust_notice_dialog_title)) },
        text = {
            SecureDialogWindow()
            Column(
                modifier =
                    Modifier
                        .heightIn(max = 380.dp)
                        .verticalScroll(scrollState),
            ) {
                Text(
                    text =
                        notice?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.trust_notice_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(closeLabel) }
        },
    )
}

private fun readTrustNoticeText(context: Context): String? =
    runCatching {
        context.resources
            .openRawResource(R.raw.trust_notice)
            .bufferedReader()
            .use { reader -> reader.readText() }
    }.getOrNull()
