package com.jeffers.phonediary.screens

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorTextUserErrorMapper
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.ProofSummary
import com.jeffers.phonediary.ui.AsyncActionButton
import com.jeffers.phonediary.ui.AsyncActionStyle
import com.jeffers.phonediary.ui.AsyncStateContainer
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.TextAction
import com.jeffers.phonediary.ui.UiAsyncState
import com.jeffers.phonediary.ui.UserErrorMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

private const val PROOF_LOAD_FAILURE = "Could not read this phone's proof just now. Try again in a moment."
private const val PROOF_WRITE_FAILURE = "Could not write the file. Check available storage and try again."

/**
 * "My proof & privacy" — the child's own view of what this phone can prove (W12-02G).
 *
 * The portal's Proof & integrity page shows the family's side. This is the phone's side, on
 * the one screen a child can open without a parent: the hardware key it enrolled with, the
 * build it is running against the version the family pinned, the last five reads of its
 * sensitive records, any pending co-sign or scheduled deletion, and a one-tap export of the
 * same facts as JSON saved wherever the child chooses.
 *
 * Zero synthetic tamper buttons: everything shown is a fact the server returned through
 * `rpc_device_proof_summary_v1`, derived from rows the child can also export.
 */
@Composable
fun ProofAndPrivacyCard(
    enrollment: Enrollment,
    errorMapper: UserErrorMapper = ErrorTextUserErrorMapper,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<UiAsyncState<ProofSummary>>(UiAsyncState.Loading) }
    var exportBusy by remember { mutableStateOf(false) }
    var exportNotice by remember { mutableStateOf<BackupNotice?>(null) }
    var pendingExport by remember { mutableStateOf<ProofSummary?>(null) }

    fun refresh() {
        state = UiAsyncState.Loading
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { runCatching { fetchProofSummary(context, enrollment) } }
            state =
                outcome.fold(
                    onSuccess = { loaded ->
                        if (loaded == null) UiAsyncState.Empty else UiAsyncState.Content(loaded)
                    },
                    onFailure = { error ->
                        UiAsyncState.Error(
                            message = errorMapper.message(error, PROOF_LOAD_FAILURE),
                            tone = PdBadgeTone.Bad,
                        )
                    },
                )
        }
    }

    LaunchedEffect(enrollment.deviceId) { refresh() }

    val saveProof =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json"),
        ) { uri ->
            val proof = pendingExport
            pendingExport = null
            if (uri == null || proof == null) {
                exportBusy = false
                return@rememberLauncherForActivityResult
            }
            exportNotice = BackupNotice.working("Saving this phone's proof…")
            scope.launch {
                exportNotice =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val text = proof.toJson(enrollment, Instant.now().toString()).toString()
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(text.toByteArray(Charsets.UTF_8))
                            } ?: error("that file could not be opened")
                            BackupNotice.calm("Saved this phone's proof to the file you chose.")
                        }.getOrElse { error ->
                            BackupNotice.failed(errorMapper.message(error, PROOF_WRITE_FAILURE))
                        }
                    }
                exportBusy = false
            }
        }

    PdCard(title = "My proof & privacy") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "This is what your phone can show for itself. Nothing here asks you to take a " +
                    "screen's word for it.",
                style = MaterialTheme.typography.bodySmall,
            )
            AsyncStateContainer(
                state = state,
                loadingLabel = "Checking this phone's proof",
                onRetry = ::refresh,
                emptyContent = {
                    Text("This phone has no proof to show yet.", style = MaterialTheme.typography.bodyMedium)
                },
            ) { proof ->
                ProofFacts(proof, uriHandler)
            }
        }
        if (state is UiAsyncState.Content) {
            AsyncActionButton(
                label = "Save my proof",
                busyLabel = "Saving this phone's proof…",
                style = AsyncActionStyle.Primary,
                busy = exportBusy,
                onClick = {
                    if (exportBusy) return@AsyncActionButton
                    exportBusy = true
                    exportNotice = BackupNotice.working("Reading this phone's proof…")
                    scope.launch {
                        val outcome =
                            withContext(Dispatchers.IO) {
                                runCatching { fetchProofSummary(context, enrollment) }
                            }
                        outcome.fold(
                            onSuccess = { latest ->
                                if (latest == null) {
                                    exportBusy = false
                                    exportNotice = BackupNotice.failed(PROOF_LOAD_FAILURE)
                                    return@fold
                                }
                                state = UiAsyncState.Content(latest)
                                pendingExport = latest
                                exportNotice = null
                                runCatching {
                                    saveProof.launch(
                                        ProofSummary.fileName(enrollment.deviceName, Instant.now()),
                                    )
                                }.onFailure {
                                    pendingExport = null
                                    exportBusy = false
                                    exportNotice =
                                        BackupNotice.failed("No file picker is available on this phone.")
                                }
                            },
                            onFailure = { error ->
                                exportBusy = false
                                exportNotice = BackupNotice.failed(errorMapper.message(error, PROOF_LOAD_FAILURE))
                            },
                        )
                    }
                },
            )
            Text(
                "The file holds these same facts — your phone's key, the app build, who has " +
                    "opened your records and any scheduled deletion — so you can keep it or " +
                    "show it to someone outside this family.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        BackupNoticeLine(notice = exportNotice)
    }
}

/**
 * The facts once they have arrived: Layer 1 sentences first, then the exact values a person
 * comparing screens needs.
 */
@Composable
private fun ProofFacts(
    proof: ProofSummary,
    uriHandler: UriHandler,
) {
    val parity = proof.apkParity
    val paritySentence =
        when (parity) {
            true -> "This app matches the version your family approved."
            false -> "This app does not match the version your family approved. Tell your parent."
            null -> "No approved app version is pinned yet, so there is nothing to compare."
        }
    Text(paritySentence, style = MaterialTheme.typography.bodyMedium)
    Text("Security chip key: ${proof.keyFingerprint}", style = MaterialTheme.typography.bodySmall)
    Text("Hardware: ${attestationWords(proof.attestationLevel)}", style = MaterialTheme.typography.bodySmall)
    if (proof.apkSha256.isNotBlank()) {
        Text("Running build: ${proof.apkSha256.take(16)}…", style = MaterialTheme.typography.bodySmall)
    }
    val rekorIndex = proof.rekorLogIndex
    if (rekorIndex != null) {
        TextAction(label = "Open the public log entry") {
            runCatching { uriHandler.openUri("https://search.sigstore.dev/?logIndex=$rekorIndex") }
        }
        Text(
            "Public log entry: search.sigstore.dev/?logIndex=$rekorIndex",
            style = MaterialTheme.typography.bodySmall,
        )
    } else {
        Text("No public log entry yet.", style = MaterialTheme.typography.bodySmall)
    }
    Text("Who has opened your records", style = MaterialTheme.typography.titleSmall)
    if (proof.reads.isEmpty()) {
        Text(
            "No one has opened your diary, location or screen text through the portal yet.",
            style = MaterialTheme.typography.bodySmall,
        )
    } else {
        proof.reads.forEach { read ->
            Text(
                "${read.category} · ${read.rows} rows · ${read.createdAt}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    proof.pending?.let { waiting ->
        Text(
            "Your family is waiting on a second signature for ${waiting.action}.",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (proof.deletionState == "pending_deletion") {
        Text(
            "Your family is scheduled for deletion. Records are erased at ${proof.deletionExecuteAfter}.",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

private fun attestationWords(level: String): String =
    when (level) {
        "strongbox" -> "StrongBox, a separate security chip"
        "tee" -> "the phone's trusted environment"
        "software" -> "a software key, not hardware-backed"
        else -> "not reported yet"
    }

private fun fetchProofSummary(
    context: Context,
    enrollment: Enrollment,
): ProofSummary? {
    val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
    api.restoreSession(enrollment.toSession())
    api.persistSessionTo(DeviceStore(context))
    return ProofSummary.parse(api.rpc(ProofSummary.RPC))
}
