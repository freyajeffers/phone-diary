package com.jeffers.phonediary.screens

// "Your copy of this diary" and the screen-preview viewer it opens.
//
// Two facts and one verb. The facts are the transparency paragraph — which categories, and
// that the family sees the same thing — and the sentence about the file's first line, which is
// written for the person holding the phone rather than the person who writes the format. The
// verb saves the same file the portal can download, wherever the child chooses to keep it.
//
// The rows are fetched before the picker opens. Fetching after it meant a refusal — a stale
// enrollment, say — left a 0-byte file that looked like a saved copy; that is exactly what the
// test phone produced the first time this ran. The answer is a live region through
// `BackupNoticeLine`: reading and writing a file takes long enough to need saying, and a
// failure has to be heard rather than found.
//
// The preview viewer is the same data from the other side: the unredacted screen snapshot
// stored locally for this child to inspect in a secure dialog.

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.DeviceExport
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.DiaryExport
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.ErrorTextUserErrorMapper
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.ScreenSchematicRecord
import com.jeffers.phonediary.data.ScreenSchematicStore
import com.jeffers.phonediary.ui.AsyncActionButton
import com.jeffers.phonediary.ui.AsyncActionStyle
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.TextAction
import com.jeffers.phonediary.ui.UserErrorMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A file waiting on the document picker, and what to say once it is written. */
private data class PendingExport(
    val text: String,
    val entries: Int,
    val truncated: Boolean,
)

@Composable
internal fun DiaryCopyCard(
    enrollment: Enrollment,
    errorMapper: UserErrorMapper = ErrorTextUserErrorMapper,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exportNotice by remember { mutableStateOf<BackupNotice?>(null) }
    var exportBusy by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<PendingExport?>(null) }
    val previewsOpenState = rememberDialogOpenState()
    val previewsOpen = previewsOpenState.isOpen
    var previewsLoading by remember { mutableStateOf(false) }
    var previews by remember { mutableStateOf<ScreenSchematicRecord?>(null) }
    LaunchedEffect(previewsOpen) {
        if (!previewsOpen) return@LaunchedEffect
        previewsLoading = true
        previews =
            withContext(Dispatchers.IO) {
                runCatching { ScreenSchematicStore(context).latest() }.getOrNull()
            }
        previewsLoading = false
    }
    var selectedPreview by remember { mutableStateOf<ScreenSchematicRecord?>(null) }
    val saveCopy =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/csv"),
        ) { uri ->
            val pending = pendingExport
            pendingExport = null
            if (uri == null || pending == null) {
                exportBusy = false
                return@rememberLauncherForActivityResult
            }
            exportNotice = BackupNotice.working("Saving your copy…")
            scope.launch {
                exportNotice =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(pending.text.toByteArray(Charsets.UTF_8))
                            } ?: error("that file could not be opened")
                            val saved = "Saved ${pending.entries} entries to the file you chose."
                            BackupNotice.calm(
                                if (pending.truncated) {
                                    "$saved The file holds the first ${DiaryExport.MAX_LIMIT} entries; " +
                                        "later entries are not in it."
                                } else {
                                    saved
                                },
                            )
                        }.getOrElse {
                            BackupNotice.failed(
                                errorMapper.message(
                                    it,
                                    fallback = "Could not write the file. Try again.",
                                ),
                            )
                        }
                    }
                exportBusy = false
            }
        }

    PdCard(title = "Your copy of this diary") {
        Text(
            "Which apps are open and for how long, screen on and off, unlocks, what is " +
                "installed, and notifications — and location or screen text only when your " +
                "family asks for it. Nothing is hidden from you: this phone can show " +
                "everything it has sent.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "Your family can see this too. Nothing here is recorded secretly.",
            style = MaterialTheme.typography.bodySmall,
        )
        AsyncActionButton(
            label = "Save my copy of this diary",
            busy = exportBusy,
            busyLabel = "Saving your copy…",
            style = AsyncActionStyle.Primary,
            onClick = {
                if (exportBusy) return@AsyncActionButton
                exportBusy = true
                exportNotice = BackupNotice.working("Reading your diary…")
                scope.launch {
                    val outcome =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val api =
                                    PhoneDiaryApi(
                                        BuildConfig.SUPABASE_URL,
                                        BuildConfig.SUPABASE_ANON_KEY,
                                    )
                                api.restoreSession(enrollment.toSession())
                                api.persistSessionTo(DeviceStore(context))
                                // An explicit window, not the RPC's 7-day default, and the
                                // server echoes back the window it used: the manifest is
                                // built from that echo, so the file never claims more than
                                // was exported.
                                val exported =
                                    api.exportDeviceEvents(
                                        from = DiaryExport.ALL_DIARY_START,
                                        to = java.time.Instant.now(),
                                        limit = DiaryExport.MAX_LIMIT,
                                    )
                                val text =
                                    DeviceExport.build(
                                        exported.rows,
                                        enrollment.deviceId,
                                        exported.from.toString(),
                                        exported.to.toString(),
                                    )
                                PendingExport(text, exported.rows.size, exported.truncated)
                            }
                        }
                    outcome.fold(
                        onSuccess = { pending ->
                            pendingExport = pending
                            // The picker is the next thing the person sees; a status line
                            // saying "Reading…" behind it would be a stale claim by then.
                            exportNotice = null
                            // The name the portal would give the same file, so a copy kept on
                            // the phone and one downloaded from the portal sort together;
                            // seconds rather than minutes keep two saves out of the same name.
                            runCatching {
                                saveCopy.launch(
                                    DeviceExport.fileName(
                                        enrollment.deviceName,
                                        "csv",
                                        java.time.Instant.now(),
                                    ),
                                )
                            }.onFailure {
                                pendingExport = null
                                exportBusy = false
                                exportNotice = BackupNotice.failed("No file picker is available on this phone.")
                            }
                        },
                        onFailure = {
                            exportBusy = false
                            exportNotice = BackupNotice.failed(ErrorText.forExport(it))
                        },
                    )
                }
            },
        )
        PrimaryAction(
            label = stringResource(R.string.screen_previews_action),
            onClick = {
                previewsOpenState.show()
                selectedPreview = null
            },
        )
        Text(
            // "checksum" is a word for the person who writes the file, not the one holding
            // the phone: say what it does instead of what it is called.
            "A file with this phone's diary — everything it has sent, or the first " +
                "${DiaryExport.MAX_LIMIT} entries if there are more — in the same shape " +
                "your family can download. The first line is a kind of fingerprint, so you can " +
                "tell whether anyone changed the file after you saved it.",
            style = MaterialTheme.typography.bodySmall,
        )
        // The child's copy is a transfer like any other: a failure has to be heard rather
        // than found.
        BackupNoticeLine(notice = exportNotice)
    }
    if (previewsOpen) {
        AlertDialog(
            onDismissRequest = { previewsOpenState.dismiss() },
            properties = secureDialogProperties(),
            title = { Text(stringResource(R.string.screen_previews_title)) },
            text = {
                SecureDialogWindow()
                when {
                    previewsLoading -> Text(stringResource(R.string.screen_preview_loading))
                    previews == null -> Text(stringResource(R.string.screen_previews_empty))
                    else ->
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.screen_previews_heading))
                            PdSecondaryButton(
                                label = previews!!.label.ifBlank { stringResource(R.string.screen_previews_title) },
                                onClick = { selectedPreview = previews },
                            )
                        }
                }
            },
            confirmButton = {
                TextAction(label = stringResource(android.R.string.ok)) {
                    previewsOpenState.dismiss()
                    selectedPreview = null
                }
            },
        )
    }
    selectedPreview?.let { selected ->
        Dialog(
            onDismissRequest = { selectedPreview = null },
            properties = secureDialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
            ) {
                SecureDialogWindow()
                Column(
                    modifier = Modifier.fillMaxSize().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextAction(
                        label = stringResource(R.string.screen_preview_close),
                        onClick = { selectedPreview = null },
                    )
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        ScreenPreviewCanvas(
                            snapshot = selected.schematic,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Text(stringResource(R.string.screen_preview_canvas_description))
                }
            }
        }
    }
}
