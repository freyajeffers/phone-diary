package com.jeffers.phonediary.screens

// The attribution the app owes, reachable on the phone rather than only in the repository.
//
// SQLCipher's Community Edition licence does not only require a notice: it requires the
// notice in a location the user can reach, naming the application interface or its
// materials. A `NOTICE` file in a git checkout is not that location, and an APK is what a
// family actually receives. So the repository's `NOTICE` is copied verbatim into
// `assets/NOTICE.txt` (tools/licensing/license-audit.mjs fails when the two differ) and
// drawn here, from the bottom of the child's home screen, alongside `assets/Apache-2.0.txt`
// so Apache-2.0 §4(a) is satisfied offline too.
//
// It is deliberately not a web page or a bundled HTML viewer: the phone may have no
// network by design, and a licence that needs connectivity to read is one the user cannot
// verify when it matters.

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.R
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.minimumTouchTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The asset the repository's `NOTICE` is copied to. Named once, checked from both sides. */
internal const val LICENCE_NOTICE_ASSET = "NOTICE.txt"

/** The verbatim Apache-2.0 licence text shipped alongside `NOTICE.txt` (Apache-2.0 §4a). */
internal const val APACHE_LICENCE_ASSET = "Apache-2.0.txt"

/**
 * "Licences and attribution" — one card whose only job is to make the files reachable.
 *
 * The licence texts are read off the main thread when the dialog opens; a build whose
 * asset is missing says so instead of drawing an empty box, because a silent blank would
 * satisfy the layout and not the licence.
 */
@Composable
internal fun LicenceCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val licenceOpen = rememberDialogOpenState()
    val open = licenceOpen.isOpen
    val notice by produceState<String?>(initialValue = null, key1 = open) {
        if (open) {
            value = withContext(Dispatchers.IO) { readNoticeText(context) }
        }
    }
    val apacheLicence by produceState<String?>(initialValue = null, key1 = open) {
        if (open) {
            value = withContext(Dispatchers.IO) { readApacheLicenceText(context) }
        }
    }
    PdCard(modifier = modifier, title = stringResource(R.string.licence_title)) {
        Text(
            stringResource(R.string.licence_sentence),
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(PhoneDiarySpacing.Sm))
        PdPrimaryButton(
            label = stringResource(R.string.licence_open),
            onClick = { licenceOpen.show() },
        )
    }
    if (open) {
        LicenceDialog(
            notice = notice,
            apacheLicence = apacheLicence,
            onDismiss = { licenceOpen.dismiss() },
        )
    }
}

/**
 * The licence texts themselves, tabbed, scrollable, and dismissible.
 *
 * `null` means "still reading", `""` and a failure both mean "this build has no readable
 * notice"; the copy for that case points at the source file rather than pretending.
 */
@Composable
private fun LicenceDialog(
    notice: String?,
    apacheLicence: String?,
    onDismiss: () -> Unit,
) {
    val closeLabel = stringResource(R.string.licence_close)
    var selectedTab by remember { mutableIntStateOf(0) }
    val scrollState = rememberScrollState()
    LaunchedEffect(selectedTab) { scrollState.scrollTo(0) }

    val activeText = if (selectedTab == 0) notice else apacheLicence

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = secureDialogProperties(),
        title = { Text(stringResource(R.string.licence_dialog_title)) },
        text = {
            SecureDialogWindow(onSecurityFailure = onDismiss)
            Column {
                LicenceTabStrip(
                    selectedTab = selectedTab,
                    onSelect = { selectedTab = it },
                )
                Spacer(Modifier.height(PhoneDiarySpacing.Sm))
                Column(
                    modifier =
                        Modifier
                            .heightIn(max = 380.dp)
                            .verticalScroll(scrollState),
                ) {
                    Text(
                        text =
                            activeText?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.licence_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(closeLabel) }
        },
    )
}

@Composable
private fun LicenceTabStrip(
    selectedTab: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabs =
        listOf(
            stringResource(R.string.licence_tab_notice),
            stringResource(R.string.licence_tab_apache),
        )
    FlowRow(
        modifier = modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
    ) {
        tabs.forEachIndexed { index, label ->
            val isSelected = index == selectedTab
            val tabTarget =
                Modifier
                    .minimumTouchTarget()
                    .selectable(selected = isSelected, role = Role.Tab, onClick = { onSelect(index) })
                    .padding(horizontal = PhoneDiarySpacing.Md, vertical = PhoneDiarySpacing.Sm)
            Text(
                text = label,
                modifier = tabTarget,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                textDecoration = if (isSelected) TextDecoration.Underline else null,
                color =
                    if (isSelected) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
        }
    }
}

private fun readNoticeText(context: Context): String? =
    runCatching {
        context.assets
            .open(LICENCE_NOTICE_ASSET)
            .bufferedReader()
            .use { reader -> reader.readText() }
    }.getOrNull()

private fun readApacheLicenceText(context: Context): String? =
    runCatching {
        context.assets
            .open(APACHE_LICENCE_ASSET)
            .bufferedReader()
            .use { reader -> reader.readText() }
    }.getOrNull()
