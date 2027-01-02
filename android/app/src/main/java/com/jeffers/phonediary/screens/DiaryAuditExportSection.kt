package com.jeffers.phonediary.screens

// The audit's export: the same report as a file the child keeps, in two shapes.
//
// This is the manual-verification path that does not need this app. The JSON carries every
// row with both the stored and the recomputed value of every hash and the sentence saying what
// each one covers, so a verifier outside the family can redo the checks with any tool. The text
// form is the same facts for a person to read.
//
// The file is written where the child chooses, through the platform document picker, exactly
// like the diary copy -- and only when they press the button. That is the whole privacy
// boundary of this card: the audit reads local rows and makes no network call, and the one
// thing that leaves the device is the export the child started.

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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.data.DiaryAudit
import com.jeffers.phonediary.data.DiaryAuditExport
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.ui.PdLiveStatusText
import com.jeffers.phonediary.ui.PdSecondaryButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

/** The two shapes an export can be saved in, named once for the button and the file name. */
private enum class AuditFormat(
    val label: String,
    val extension: String,
    val mime: String,
) {
    Json("Save as JSON", "json", "application/json"),
    Text("Save as text", "txt", "text/plain"),
}

@Composable
internal fun AuditExport(
    report: DiaryAudit.Report,
    enrollment: Enrollment,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Pair<AuditFormat, String>?>(null) }
    var notice by remember { mutableStateOf("") }

    val save =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            val (format, text) = pending ?: return@rememberLauncherForActivityResult
            pending = null
            if (uri == null) {
                notice = "Nothing was saved."
                return@rememberLauncherForActivityResult
            }
            scope.launch {
                notice =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(text.toByteArray(Charsets.UTF_8))
                            } ?: error("that file could not be opened")
                            "Saved the ${format.extension.uppercase()} audit to the file you chose."
                        }.getOrElse { error ->
                            "Could not write the file: ${error.message ?: "unknown error"}"
                        }
                    }
            }
        }

    fun start(format: AuditFormat) {
        pending = format to "reading"
        scope.launch {
            val text =
                withContext(Dispatchers.IO) {
                    when (format) {
                        AuditFormat.Json -> DiaryAuditExport.json(report, enrollment.deviceId)
                        AuditFormat.Text -> DiaryAuditExport.text(report, enrollment.deviceId)
                    }
                }
            pending = format to text
            runCatching {
                save.launch(
                    DiaryAuditExport.fileName(enrollment.deviceName, format.extension, Instant.now()),
                )
            }.onFailure {
                pending = null
                notice = "No file picker is available on this phone."
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "The export holds every row with the hash that was stored and the one this phone " +
                "computed, what each hash covers, and the chain link of each event -- so " +
                "someone outside this family can check it without this app.",
            style = MaterialTheme.typography.bodySmall,
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PdSecondaryButton(label = AuditFormat.Json.label, onClick = { start(AuditFormat.Json) })
            PdSecondaryButton(label = AuditFormat.Text.label, onClick = { start(AuditFormat.Text) })
        }
        if (notice.isNotBlank()) {
            PdLiveStatusText(text = notice, style = MaterialTheme.typography.bodySmall)
        }
    }
}
