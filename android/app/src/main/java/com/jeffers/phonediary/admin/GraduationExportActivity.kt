package com.jeffers.phonediary.admin

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.jeffers.phonediary.security.SecureWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Writes and verifies the complete graduation archive before owner hand-back.
 *
 * SAF providers may return successfully after a partial write, so each document is read from the
 * provider again. Device Owner teardown is attempted only after all three content documents and
 * the manifest match; cancellation, an unavailable stream, truncation, or a malformed signed
 * authorization leaves ownership untouched.
 */
class GraduationExportActivity : ComponentActivity() {
    private val createDocument =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            handleCreated(uri)
        }

    private lateinit var documents: List<GraduationArchive.Document>
    private var nextDocument = 0
    private var manifestText = ""
    private var writingManifest = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecureWindow.apply(this, secure = true)
        documents =
            GraduationArchive.documents(
                policyHistory = intent.getStringExtra(EXTRA_POLICY_HISTORY).orEmpty(),
                consentReceipts = intent.getStringExtra(EXTRA_CONSENT_RECEIPTS).orEmpty(),
                unenrollReport = intent.getStringExtra(EXTRA_UNENROLL_REPORT).orEmpty(),
            )
        manifestText = GraduationArchive.manifest(documents)
        launchNext()
    }

    private fun launchNext() {
        val target =
            when {
                nextDocument < documents.size -> documents[nextDocument].name
                !writingManifest -> {
                    writingManifest = true
                    GraduationArchive.MANIFEST
                }
                else -> return
            }
        runCatching { createDocument.launch(target) }
            .onFailure { abort("export_picker_unavailable") }
    }

    private fun handleCreated(uri: Uri?) {
        if (uri == null) return abort("export_cancelled")
        val content = if (writingManifest) manifestText else documents[nextDocument].content
        val name = if (writingManifest) GraduationArchive.MANIFEST else documents[nextDocument].name
        if (!write(uri, name, content)) return abort("export_write_failed")
        if (writingManifest) {
            verifyAndRelease()
        } else {
            nextDocument++
            launchNext()
        }
    }

    private fun verifyAndRelease() {
        val readBack = mutableMapOf<String, String>()
        for (document in documents) {
            val content = read(document.name) ?: return abort("export_read_failed")
            readBack[document.name] = content
        }
        // The provider URI is not persisted until the callback; re-read the manifest from the
        // URI that was just selected and compare it byte-for-byte with the computed one.
        // `readManifest` is set by write/read in one operation below to avoid trusting a name.
        val manifestUri = lastUri ?: return abort("manifest_missing")
        val readManifest = readUri(manifestUri) ?: return abort("manifest_read_failed")
        if (readManifest != manifestText) return abort("manifest_corrupt")
        if (GraduationArchive.verify(documents, readBack) !is GraduationArchive.Verdict.Ok) {
            return abort("export_corrupt")
        }
        val command = intent.getStringExtra(EXTRA_SIGNED_UNENROLL_COMMAND).orEmpty()
        if (command.isNotBlank()) {
            val appContext = applicationContext
            lifecycleScope.launch {
                val report =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            DeviceOwnerUnenroller.unenrollRemote(
                                appContext,
                                Json.parseToJsonElement(command).jsonObject,
                            )
                        }.getOrNull()
                    }
                if (isFinishing || isDestroyed) return@launch
                if (report == null || !report.ownerCleared) {
                    abort("owner_handback_failed")
                } else {
                    setResult(RESULT_OK)
                    finish()
                }
            }
            return
        }
        setResult(RESULT_OK)
        finish()
    }

    private var lastUri: Uri? = null
    private val writtenUris = mutableMapOf<String, Uri>()

    private fun write(
        uri: Uri,
        name: String,
        content: String,
    ): Boolean {
        writtenUris[name] = uri
        lastUri = if (writingManifest) uri else lastUri
        return runCatching {
            contentResolver.openOutputStream(uri, "wt")?.use { stream ->
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.flush()
            } ?: return false
            readUri(uri) == content
        }.getOrDefault(false)
    }

    private fun read(name: String): String? = writtenUris[name]?.let(::readUri)

    private fun readUri(uri: Uri): String? =
        runCatching {
            contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()

    private fun abort(reason: String) {
        setResult(Activity.RESULT_CANCELED, Intent().putExtra(EXTRA_ERROR, reason))
        finish()
    }

    companion object {
        const val EXTRA_POLICY_HISTORY = "policy_history"
        const val EXTRA_CONSENT_RECEIPTS = "consent_receipts"
        const val EXTRA_UNENROLL_REPORT = "unenroll_report"
        const val EXTRA_SIGNED_UNENROLL_COMMAND = "signed_unenroll_command"
        const val EXTRA_ERROR = "error"
    }
}
