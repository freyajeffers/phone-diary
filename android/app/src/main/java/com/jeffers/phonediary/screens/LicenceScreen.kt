package com.jeffers.phonediary.screens

// The attribution the app owes, reachable on the phone rather than only in the repository.
//
// SQLCipher's Community Edition licence does not only require a notice: it requires the
// notice in a location the user can reach, naming the application interface or its
// materials. A `NOTICE` file in a git checkout is not that location, and an APK is what a
// family actually receives. So the repository's `NOTICE` is copied verbatim into
// `assets/NOTICE.txt` (tools/licensing/license-audit.mjs fails when the two differ) and
// drawn here, from the bottom of the child's home screen.
//
// It is deliberately not a web page or a bundled HTML viewer: the phone may have no
// network by design, and a licence that needs connectivity to read is one the user cannot
// verify when it matters.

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

/** The asset the repository's `NOTICE` is copied to. Named once, checked from both sides. */
internal const val LICENCE_NOTICE_ASSET = "NOTICE.txt"

/**
 * "Licences and attribution" — one card whose only job is to make the file reachable.
 *
 * The notice is read off the main thread and only when the dialog opens; a build whose
 * asset is missing says so instead of drawing an empty box, because a silent blank would
 * satisfy the layout and not the licence.
 */
@Composable
internal fun LicenceCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val notice by produceState<String?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { readNoticeText(context) }
    }
    PdCard(modifier = modifier, title = stringResource(R.string.licence_title)) {
        Text(
            stringResource(R.string.licence_sentence),
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(PhoneDiarySpacing.Sm))
        PdPrimaryButton(
            label = stringResource(R.string.licence_open),
            onClick = { open = true },
        )
    }
    if (open) {
        LicenceDialog(notice = notice, onDismiss = { open = false })
    }
}

/**
 * The notice itself, scrollable and dismissible.
 *
 * `null` means "still reading", `""` and a failure both mean "this build has no readable
 * notice"; the copy for that case points at the source file rather than pretending.
 */
@Composable
private fun LicenceDialog(
    notice: String?,
    onDismiss: () -> Unit,
) {
    val closeLabel = stringResource(R.string.licence_close)
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = secureDialogProperties(),
        title = { Text(stringResource(R.string.licence_dialog_title)) },
        text = {
            SecureDialogWindow()
            Column(
                modifier =
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = notice?.takeIf { it.isNotBlank() } ?: stringResource(R.string.licence_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(closeLabel) }
        },
    )
}

private fun readNoticeText(context: Context): String? =
    runCatching {
        context.assets
            .open(LICENCE_NOTICE_ASSET)
            .bufferedReader()
            .use { reader -> reader.readText() }
    }.getOrNull()
