package com.jeffers.phonediary.screens

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.ProofSummary
import com.jeffers.phonediary.ui.LocaleTime
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.TextAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

private class ProofFileOpenException : Exception()

private data class LocalizedNotice(
    val text: LocalizedText,
    val tone: BackupNotice.Tone,
    val detailError: String? = null,
    val fileOpenFailed: Boolean = false,
)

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
fun ProofAndPrivacyCard(enrollment: Enrollment) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var summary by remember { mutableStateOf<ProofSummary?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failure by remember { mutableStateOf<LocalizedText?>(null) }
    var exportNotice by remember { mutableStateOf<LocalizedNotice?>(null) }
    var pendingExport by remember { mutableStateOf<ProofSummary?>(null) }

    LaunchedEffect(enrollment.deviceId) {
        loading = true
        val outcome = withContext(Dispatchers.IO) { runCatching { fetchProofSummary(context, enrollment) } }
        val loaded = outcome.getOrNull()
        summary = loaded
        failure = if (loaded == null) LocalizedText(R.string.proof_load_error) else null
        loading = false
    }

    val saveProof =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json"),
        ) { uri ->
            val proof = pendingExport
            pendingExport = null
            if (uri == null || proof == null) return@rememberLauncherForActivityResult
            exportNotice = LocalizedNotice(LocalizedText(R.string.proof_export_saving), BackupNotice.Tone.Working)
            scope.launch {
                exportNotice =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val text = proof.toJson(enrollment, Instant.now().toString()).toString()
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(text.toByteArray(Charsets.UTF_8))
                            } ?: throw ProofFileOpenException()
                            LocalizedNotice(LocalizedText(R.string.proof_export_saved), BackupNotice.Tone.Calm)
                        }.getOrElse { err ->
                            LocalizedNotice(
                                text = LocalizedText(R.string.proof_export_write_failed),
                                tone = BackupNotice.Tone.Failed,
                                detailError = err.message,
                                fileOpenFailed = err is ProofFileOpenException,
                            )
                        }
                    }
            }
        }

    PdCard(title = stringResource(R.string.proof_card_title)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                stringResource(R.string.proof_card_intro),
                style = MaterialTheme.typography.bodySmall,
            )
            val proof = summary
            when {
                loading -> Text(stringResource(R.string.proof_loading), style = MaterialTheme.typography.bodyMedium)
                proof == null ->
                    Text(
                        failure?.resolve() ?: stringResource(R.string.proof_empty),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                else -> ProofFacts(proof, uriHandler)
            }
            if (proof != null) {
                PrimaryAction(
                    label = stringResource(R.string.proof_save_action),
                    onClick = {
                        exportNotice =
                            LocalizedNotice(LocalizedText(R.string.proof_export_reading), BackupNotice.Tone.Working)
                        scope.launch {
                            val outcome =
                                withContext(Dispatchers.IO) {
                                    runCatching { fetchProofSummary(context, enrollment) }
                                }
                            val latest = outcome.getOrNull()
                            if (latest == null) {
                                exportNotice =
                                    LocalizedNotice(
                                        LocalizedText(R.string.proof_export_read_failed),
                                        BackupNotice.Tone.Failed,
                                    )
                            } else {
                                summary = latest
                                pendingExport = latest
                                exportNotice = null
                                runCatching {
                                    saveProof.launch(
                                        ProofSummary.fileName(enrollment.deviceName, Instant.now()),
                                    )
                                }.onFailure {
                                    pendingExport = null
                                    exportNotice =
                                        LocalizedNotice(
                                            LocalizedText(R.string.proof_export_no_picker),
                                            BackupNotice.Tone.Failed,
                                        )
                                }
                            }
                        }
                    },
                )
                Text(
                    stringResource(R.string.proof_save_description),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            val resolvedNotice =
                exportNotice?.let { notice ->
                    val sentence =
                        if (notice.text.resId == R.string.proof_export_write_failed) {
                            val reason =
                                when {
                                    notice.fileOpenFailed -> stringResource(R.string.proof_export_file_open_failed)
                                    !notice.detailError.isNullOrBlank() -> notice.detailError
                                    else -> stringResource(R.string.proof_export_unknown_error)
                                }
                            stringResource(R.string.proof_export_write_failed, reason)
                        } else {
                            notice.text.resolve()
                        }
                    BackupNotice(sentence, notice.tone)
                }
            BackupNoticeLine(notice = resolvedNotice)
        }
    }
}

/**
 * The facts once they have arrived: plain-language sentences first, with exact cryptographic
 * identifiers tucked into a collapsible technical details section for power users.
 */
@Composable
private fun ProofFacts(
    proof: ProofSummary,
    uriHandler: UriHandler,
) {
    var showTechnical by remember { mutableStateOf(false) }
    val paritySentence =
        stringResource(
            when (proof.apkParity) {
                true -> R.string.proof_parity_match
                false -> R.string.proof_parity_mismatch
                null -> R.string.proof_parity_unverified
            },
        )
    Text(paritySentence, style = MaterialTheme.typography.bodyMedium)
    Text(stringResource(R.string.proof_hardware_key_explanation), style = MaterialTheme.typography.bodySmall)
    Text(
        stringResource(R.string.proof_hardware_label, stringResource(attestationLevelRes(proof.attestationLevel))),
        style = MaterialTheme.typography.bodySmall,
    )
    val rekorIndex = proof.rekorLogIndex
    if (rekorIndex != null) {
        Text(stringResource(R.string.proof_sigstore_explanation), style = MaterialTheme.typography.bodySmall)
        TextAction(label = stringResource(R.string.proof_open_public_log_action)) {
            runCatching { uriHandler.openUri("https://search.sigstore.dev/?logIndex=$rekorIndex") }
        }
    } else {
        Text(stringResource(R.string.proof_no_public_log), style = MaterialTheme.typography.bodySmall)
    }
    Text(stringResource(R.string.proof_reads_heading), style = MaterialTheme.typography.titleSmall)
    if (proof.reads.isEmpty()) {
        Text(
            stringResource(R.string.proof_reads_empty),
            style = MaterialTheme.typography.bodySmall,
        )
    } else {
        proof.reads.forEach { read ->
            val categoryLabel =
                readCategoryRes(read.category)?.let { stringResource(it) }
                    ?: readableSlugFallback(read.category).ifBlank { stringResource(R.string.proof_category_records) }
            val countForPlural = read.rows.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val rowsLabel = pluralStringResource(R.plurals.proof_read_rows, countForPlural, read.rows)
            val timestampLabel =
                LocaleTime
                    .formatIsoTimestamp(read.createdAt)
                    .ifBlank { stringResource(R.string.proof_timestamp_unavailable) }
            Text(
                stringResource(R.string.proof_read_row, categoryLabel, rowsLabel, timestampLabel),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    proof.pending?.let { waiting ->
        val actionLabel =
            pendingActionRes(waiting.action)?.let { stringResource(it) }
                ?: readableSlugFallback(waiting.action, capitalizeFirst = false)
        Text(
            stringResource(R.string.proof_pending_cosign, actionLabel),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (proof.deletionState == "pending_deletion") {
        val formattedAfter = LocaleTime.formatIsoTimestamp(proof.deletionExecuteAfter)
        val deletionSentence =
            if (formattedAfter.isNotBlank()) {
                stringResource(R.string.proof_deletion_scheduled, formattedAfter)
            } else {
                stringResource(R.string.proof_deletion_scheduled_unknown_time)
            }
        Text(deletionSentence, style = MaterialTheme.typography.bodyMedium)
    }
    TextAction(
        label = stringResource(if (showTechnical) R.string.proof_technical_hide else R.string.proof_technical_show),
    ) {
        showTechnical = !showTechnical
    }
    if (showTechnical) {
        ProofTechnicalDetails(proof)
    }
}

@Composable
private fun ProofTechnicalDetails(proof: ProofSummary) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (proof.keyFingerprint.isNotBlank()) {
            Text(
                stringResource(R.string.proof_technical_key_fingerprint, proof.keyFingerprint),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (proof.apkSha256.isNotBlank()) {
            Text(
                stringResource(R.string.proof_technical_running_build, proof.apkSha256),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (proof.appVersion.isNotBlank()) {
            Text(
                stringResource(R.string.proof_technical_app_version, proof.appVersion),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        proof.rekorLogIndex?.let { rekorIndex ->
            Text(
                stringResource(R.string.proof_technical_public_log_url, "search.sigstore.dev/?logIndex=$rekorIndex"),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@StringRes
internal fun attestationLevelRes(level: String): Int =
    when (level.trim().lowercase()) {
        "strongbox" -> R.string.proof_attestation_strongbox
        "tee" -> R.string.proof_attestation_tee
        "software" -> R.string.proof_attestation_software
        else -> R.string.proof_attestation_unknown
    }

@StringRes
internal fun readCategoryRes(category: String): Int? =
    when (category.trim().lowercase()) {
        "diary" -> R.string.proof_category_diary
        "export" -> R.string.proof_category_export
        "audit" -> R.string.proof_category_audit
        "location" -> R.string.proof_category_location
        "location_coarse" -> R.string.proof_category_location_coarse
        "location_precise" -> R.string.proof_category_location_precise
        "media" -> R.string.proof_category_media
        "calls" -> R.string.proof_category_calls
        "sms" -> R.string.proof_category_sms
        "screen_text" -> R.string.proof_category_screen_text
        "records" -> R.string.proof_category_records
        else -> null
    }

@StringRes
internal fun pendingActionRes(action: String): Int? =
    when (action.trim().lowercase()) {
        "delete_family" -> R.string.proof_action_delete_family
        "reset_device" -> R.string.proof_action_reset_device
        "unenroll" -> R.string.proof_action_unenroll
        "add_parent" -> R.string.proof_action_add_parent
        "remove_parent" -> R.string.proof_action_remove_parent
        "demote_parent" -> R.string.proof_action_demote_parent
        "claim_same_email" -> R.string.proof_action_claim_same_email
        "device_key_swap" -> R.string.proof_action_device_key_swap
        "device_transfer" -> R.string.proof_action_device_transfer
        "rotate_breakglass_seed" -> R.string.proof_action_rotate_breakglass_seed
        "revoke_device" -> R.string.proof_action_revoke_device
        "set_home" -> R.string.proof_action_set_home
        "clear_home" -> R.string.proof_action_clear_home
        "set_retention" -> R.string.proof_action_set_retention
        "delete_child_entity" -> R.string.proof_action_delete_child_entity
        "merge_child_entities" -> R.string.proof_action_merge_child_entities
        else -> null
    }

/**
 * Turns an unrecognized server slug (such as `custom_audit_view`) into readable words
 * without crashing or showing underscores directly.
 */
internal fun readableSlugFallback(
    raw: String,
    capitalizeFirst: Boolean = true,
): String {
    val words =
        raw
            .trim()
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(Regex("\\s+"), " ")
    if (words.isEmpty()) return ""
    return if (capitalizeFirst) {
        words.replaceFirstChar { it.uppercaseChar() }
    } else {
        words
    }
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
