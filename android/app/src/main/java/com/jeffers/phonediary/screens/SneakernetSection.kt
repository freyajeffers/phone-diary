package com.jeffers.phonediary.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import com.jeffers.phonediary.sneakernet.SneakernetCopy
import com.jeffers.phonediary.sneakernet.SneakernetFormat
import com.jeffers.phonediary.sneakernet.SneakernetTransfer
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.TextAction
import com.jeffers.phonediary.ui.minimumTouchTarget
import kotlinx.coroutines.launch

/**
 * The days the network is not there.
 *
 * A phone with no signal still records; what it cannot do is tell anyone. This card is the
 * way across: save the unsent queue to a file, carry it to a machine with a connection, and
 * bring the family's latest rules back on a file. Both files are encrypted with a sentence
 * the parent types here and on the portal, so the carrier — a USB stick, a camera roll, a
 * chat app — learns nothing from them.
 *
 * Three things this screen must not do, and does not:
 *
 *  * it never deletes the queue on export — a file copied but never delivered must not cost
 *    the child their diary, so the queue settles normally once a sync reaches the server;
 *  * it never claims a bundle was delivered — it says the file was written, which is the
 *    only thing it can know;
 *  * it never applies a policy it could not verify — a file is not more trustworthy than
 *    HTTPS, and [SneakernetTransfer.importPolicy] checks the same signature the network
 *    path checks.
 */
@Composable
fun SneakernetSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val passphraseState = rememberTextFieldState()
    val passphrase = passphraseState.text.toString()
    var notice by remember { mutableStateOf<BackupNotice?>(null) }
    val busy = notice?.tone == BackupNotice.Tone.Working
    val ready = passphrase.length >= SneakernetFormat.MIN_PASSPHRASE_LENGTH && !busy
    val passphraseHint =
        "At least ${SneakernetFormat.MIN_PASSPHRASE_LENGTH} characters. " +
            "Use the same one on the portal."
    val shortPassphrase = passphrase.isNotEmpty() && passphrase.length < SneakernetFormat.MIN_PASSPHRASE_LENGTH
    val failureMessage = notice?.takeIf { it.tone == BackupNotice.Tone.Failed }?.sentence
    val errorText =
        when {
            failureMessage != null -> failureMessage
            shortPassphrase -> passphraseHint
            else -> null
        }

    val createDocument =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream"),
        ) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            notice = BackupNotice.working("Writing the bundle…")
            scope.launch {
                val outcome =
                    runCatching {
                        SneakernetTransfer.exportEvents(context, uri, passphrase.toCharArray())
                    }
                notice =
                    outcome.fold(
                        onSuccess = { written ->
                            BackupNotice.calm(
                                "Bundle written: ${written.events} ${plural(written.events)} waiting to send. " +
                                    "Nothing was removed from this phone.",
                            )
                        },
                        onFailure = { failure -> BackupNotice.failed(SneakernetCopy.sentenceFor(failure)) },
                    )
            }
        }

    val openDocument =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            notice = BackupNotice.working("Reading the bundle…")
            scope.launch {
                val outcome =
                    runCatching {
                        SneakernetTransfer.importPolicy(context, uri, passphrase.toCharArray())
                    }
                notice =
                    outcome.fold(
                        onSuccess = { applied ->
                            BackupNotice.calm("Policy ${applied.revision} applied from the file.")
                        },
                        onFailure = { failure -> BackupNotice.failed(SneakernetCopy.sentenceFor(failure)) },
                    )
            }
        }

    PdCard(title = "Offline bundle") {
        Text(
            "When this phone has no signal, carry the diary as a file. Both directions are " +
                "encrypted with a passphrase you type here and on the portal.",
        )
        OutlinedSecureTextField(
            state = passphraseState,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .minimumTouchTarget()
                    .semantics {
                        if (errorText != null) error(errorText)
                    },
            label = { Text("Bundle passphrase") },
            isError = errorText != null,
            supportingText = {
                Text(passphraseHint)
            },
            textObfuscationMode = TextObfuscationMode.Hidden,
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
            onKeyboardAction = {
                if (ready) {
                    runCatching { createDocument.launch(EXPORT_FILE_NAME) }
                        .onFailure { notice = BackupNotice.failed("No file picker is available on this phone.") }
                }
            },
        )
        PdActionFlow {
            PrimaryAction(
                label = "Save unsent diary as a file",
                enabled = ready,
                onClick = {
                    runCatching { createDocument.launch(EXPORT_FILE_NAME) }
                        .onFailure { notice = BackupNotice.failed("No file picker is available on this phone.") }
                },
            )
        }
        PdActionFlow {
            TextAction(
                label = "Load a policy from a file",
                enabled = ready,
                onClick = {
                    runCatching { openDocument.launch(arrayOf("*/*")) }
                        .onFailure { notice = BackupNotice.failed("No file picker is available on this phone.") }
                },
            )
        }
        notice?.let { current -> BackupNoticeLine(current) }
    }
}

private fun plural(count: Int): String = if (count == 1) "entry" else "entries"

/** The default file name: what it is, not what it is about. */
private const val EXPORT_FILE_NAME = "phone-diary-bundle.pdsn"
