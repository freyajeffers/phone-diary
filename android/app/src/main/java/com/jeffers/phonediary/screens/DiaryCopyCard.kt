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
// The preview viewer is the same data from the other side: the screens the family stored, as a
// content-free schematic or their verbatim text, in a secure dialog. It lives with this card
// because it is opened from it, and it is the reason this file is longer than a card.

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.ScreenSnapshot
import com.jeffers.phonediary.data.myScreenSnapshot
import com.jeffers.phonediary.data.myScreenSnapshots
import com.jeffers.phonediary.ui.LocaleTime
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.TextAction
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
internal fun DiaryCopyCard(enrollment: Enrollment) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exportNotice by remember { mutableStateOf<BackupNotice?>(null) }
    var pendingExport by remember { mutableStateOf<PendingExport?>(null) }
    val previewsOpenState = rememberDialogOpenState()
    val previewsOpen = previewsOpenState.isOpen
    var previewsLoading by remember { mutableStateOf(false) }
    var previewsError by remember { mutableStateOf(false) }
    var previews by remember { mutableStateOf<List<ScreenSnapshot>>(emptyList()) }
    var previewsLoaded by remember { mutableStateOf(false) }
    // Loading is a property of the dialog being open, not of the tap that opened it: after a
    // rotation the flag is restored while this data is not, so the click alone would leave a
    // restored dialog showing "no previews" without ever asking. `previewsLoaded` keeps an
    // empty successful answer from re-fetching on every recomposition.
    LaunchedEffect(previewsOpen, previewsLoaded) {
        if (!previewsOpen || previewsLoaded) return@LaunchedEffect
        previewsLoading = true
        previewsError = false
        val result =
            withContext(Dispatchers.IO) {
                runCatching {
                    PhoneDiaryApi(
                        BuildConfig.SUPABASE_URL,
                        BuildConfig.SUPABASE_ANON_KEY,
                    ).also {
                        it.restoreSession(enrollment.toSession())
                        it.persistSessionTo(DeviceStore(context))
                    }.myScreenSnapshots(limit = 30)
                }
            }
        result.fold(
            onSuccess = { rows ->
                previews = rows.filterNot { it.isExpired() }
                previewsError = false
            },
            onFailure = {
                previews = emptyList()
                previewsError = true
            },
        )
        previewsLoaded = true
        previewsLoading = false
    }
    var selectedPreview by remember { mutableStateOf<ScreenSnapshot?>(null) }
    var selectedLoading by remember { mutableStateOf(false) }
    var selectedError by remember { mutableStateOf(false) }
    var selectedExpired by remember { mutableStateOf(false) }
    var rawPreview by remember { mutableStateOf(false) }
    val saveCopy =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/csv"),
        ) { uri ->
            val pending = pendingExport
            pendingExport = null
            if (uri == null || pending == null) return@rememberLauncherForActivityResult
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
                            BackupNotice.failed("Could not write the file: ${it.message ?: "unknown error"}")
                        }
                    }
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
        PrimaryAction(
            label = "Save my copy of this diary",
            onClick = {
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
                            saveCopy.launch(
                                DeviceExport.fileName(
                                    enrollment.deviceName,
                                    "csv",
                                    java.time.Instant.now(),
                                ),
                            )
                        },
                        onFailure = { exportNotice = BackupNotice.failed(ErrorText.forExport(it)) },
                    )
                }
            },
        )
        PrimaryAction(
            label = stringResource(R.string.screen_previews_action),
            onClick = {
                // Opening (or re-opening) always fetches again: the effect above does the
                // work, keyed on the dialog being open.
                previewsLoaded = false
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
        if (selectedPreview != null) {
            Dialog(
                onDismissRequest = {
                    selectedPreview = null
                    selectedError = false
                    selectedExpired = false
                },
                properties = secureDialogProperties(usePlatformDefaultWidth = false),
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    SecureDialogWindow()
                    ScreenPreviewFullScreenBody(
                        selected = selectedPreview,
                        raw = rawPreview,
                        onRawChange = { rawPreview = it },
                        onBack = {
                            selectedPreview = null
                            selectedError = false
                            selectedExpired = false
                            rawPreview = false
                        },
                    )
                }
            }
        } else {
            AlertDialog(
                onDismissRequest = { previewsOpenState.dismiss() },
                properties = secureDialogProperties(),
                title = { Text(stringResource(R.string.screen_previews_title)) },
                text = {
                    SecureDialogWindow()
                    ScreenPreviewDialogBody(
                        loading = previewsLoading || selectedLoading,
                        listError = previewsError,
                        detailError = selectedError,
                        detailExpired = selectedExpired,
                        previews = previews,
                        selected = null,
                        onSelect = { eventId ->
                            selectedLoading = true
                            selectedError = false
                            selectedExpired = false
                            scope.launch {
                                val result =
                                    withContext(Dispatchers.IO) {
                                        runCatching {
                                            PhoneDiaryApi(
                                                BuildConfig.SUPABASE_URL,
                                                BuildConfig.SUPABASE_ANON_KEY,
                                            ).also {
                                                it.restoreSession(enrollment.toSession())
                                                it.persistSessionTo(DeviceStore(context))
                                            }.myScreenSnapshot(eventId)
                                        }
                                    }
                                result.fold(
                                    onSuccess = { snapshot ->
                                        val expired = snapshot?.isExpired() == true
                                        selectedPreview = snapshot?.takeUnless { expired }
                                        selectedExpired = expired
                                        selectedError = snapshot == null
                                    },
                                    onFailure = { selectedError = true },
                                )
                                selectedLoading = false
                            }
                        },
                        onBack = {
                            selectedPreview = null
                            selectedError = false
                            selectedExpired = false
                            rawPreview = false
                        },
                    )
                },
                confirmButton = {
                    TextAction(label = stringResource(android.R.string.ok)) {
                        previewsOpenState.dismiss()
                        selectedPreview = null
                    }
                },
            )
        }
    }
}

@Composable
private fun ScreenPreviewFullScreenBody(
    selected: ScreenSnapshot?,
    raw: Boolean,
    onRawChange: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    if (selected == null) return
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextAction(label = stringResource(R.string.screen_previews_heading), onClick = onBack)
        // The same two views the parent's portal offers. The toggle only changes how the
        // already-fetched payload is drawn; neither branch writes it anywhere.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PdSecondaryButton(
                label = stringResource(R.string.screen_preview_schematic),
                onClick = { onRawChange(false) },
            )
            PdSecondaryButton(
                label = stringResource(R.string.screen_preview_raw_data),
                onClick = { onRawChange(true) },
            )
        }
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            if (raw) {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = selected.snapshot.verbatimJson(),
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(R.string.screen_preview_screen_text_label),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text =
                            selected.screenText.ifBlank {
                                stringResource(R.string.screen_preview_no_text)
                            },
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (selected.truncated) {
                        Text(stringResource(R.string.screen_preview_text_truncated))
                    }
                }
            } else {
                ScreenPreviewCanvas(
                    snapshot = selected.schematic,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        if (!raw) Text(stringResource(R.string.screen_preview_canvas_description))
        selected.expiresAtMillis?.let { expires ->
            Text(
                stringResource(
                    R.string.screen_preview_expires_label,
                    LocaleTime.short(expires),
                ),
            )
        }
    }
}

@Composable
private fun ScreenPreviewDialogBody(
    loading: Boolean,
    listError: Boolean,
    detailError: Boolean,
    detailExpired: Boolean,
    previews: List<ScreenSnapshot>,
    selected: ScreenSnapshot?,
    onSelect: (String) -> Unit,
    onBack: () -> Unit,
) {
    if (loading) {
        Text(stringResource(R.string.screen_preview_loading))
        return
    }
    if (selected == null) {
        when {
            detailExpired -> Text(stringResource(R.string.screen_preview_expired))
            detailError -> Text(stringResource(R.string.screen_preview_error))
            listError -> Text(stringResource(R.string.screen_previews_error))
            previews.isEmpty() -> Text(stringResource(R.string.screen_previews_empty))
            else ->
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.screen_previews_heading))
                    previews.forEach { preview ->
                        val app =
                            preview.appLabel?.takeIf { it.isNotBlank() }
                                ?: preview.appPackage?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.screen_preview_unknown_app)
                        val timestamp = preview.observedAtMillis?.let { LocaleTime.short(it) } ?: "—"
                        PdSecondaryButton(
                            label = "$app · $timestamp",
                            onClick = { onSelect(preview.eventId) },
                        )
                    }
                }
        }
        return
    }
    if (detailError || selected.isExpired()) {
        Text(
            stringResource(
                if (selected.isExpired()) {
                    R.string.screen_preview_expired
                } else {
                    R.string.screen_preview_unavailable
                },
            ),
        )
        return
    }
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextAction(label = stringResource(R.string.screen_previews_heading), onClick = onBack)
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 320.dp),
            contentAlignment = Alignment.Center,
        ) {
            ScreenPreviewCanvas(
                snapshot = selected.schematic,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(stringResource(R.string.screen_preview_canvas_description))
        selected.expiresAtMillis?.let { expires ->
            Text(
                stringResource(
                    R.string.screen_preview_expires_label,
                    LocaleTime.short(expires),
                ),
            )
        }
    }
}
