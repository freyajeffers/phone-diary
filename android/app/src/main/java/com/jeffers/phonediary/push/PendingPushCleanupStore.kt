package com.jeffers.phonediary.push

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.db.SecureErase
import com.jeffers.phonediary.security.DeviceKeyVault
import com.jeffers.phonediary.security.VaultDomains
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Keeps the old enrollment needed to remove an endpoint after re-pair/reset.
 * It is separate from the current endpoint and current enrollment so delayed
 * cleanup cannot authenticate as a newly paired device.
 */
object PendingPushCleanupStore {
    private const val TAG = "PD_PUSH_CLEANUP"
    private const val FILE_NAME = "push-endpoint-cleanup.json"
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun save(
        context: Context,
        enrollment: Enrollment,
        connectorInstance: String? = null,
    ) {
        val file = file(context)
        file.parentFile?.mkdirs()
        val plaintext =
            json.encodeToString(
                PendingCleanup.serializer(),
                PendingCleanup(enrollment, connectorInstance),
            )
        val ciphertext =
            DeviceKeyVault.seal(
                plaintext.toByteArray(StandardCharsets.UTF_8),
                VaultDomains.PUSH_CLEANUP,
            )
        file.writeText(ciphertext, StandardCharsets.UTF_8)
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }

    @Synchronized
    fun load(context: Context): Enrollment? = loadPending(context)?.enrollment

    @Synchronized
    fun loadConnectorInstance(context: Context): String? = loadPending(context)?.connectorInstance

    private fun loadPending(context: Context): PendingCleanup? =
        runCatching {
            val file = file(context)
            if (!file.exists()) migrateLegacyFile(context)
            if (!file.exists()) return null
            val opened =
                DeviceKeyVault.openTagged(
                    file.readText(StandardCharsets.UTF_8),
                    VaultDomains.PUSH_CLEANUP,
                )
            val pending =
                json.decodeFromString(
                    PendingCleanup.serializer(),
                    opened.plaintext.toString(StandardCharsets.UTF_8),
                )
            if (opened.legacy) {
                // Written before slots existed: rewritten under this store's label (R12-A2-04).
                runCatching { save(context, pending.enrollment, pending.connectorInstance) }
            }
            pending
        }.onFailure { error ->
            Log.w(TAG, "Could not read the wrapped push cleanup enrollment", error)
        }.getOrNull()

    @Synchronized
    fun clear(context: Context) {
        // Erased, not unlinked: this file carries a previous enrollment (its wrapped key
        // and family identity), and a delete leaves it in the blocks. @Synchronized is the
        // lock the readers take, so no load can see a half-erased document.
        SecureErase.eraseChecked(file(context))
    }

    private fun migrateLegacyFile(context: Context) {
        val legacy = File(context.noBackupFilesDir, LEGACY_FILE_NAME)
        if (!legacy.exists()) return
        val pending =
            runCatching {
                json.decodeFromString(PendingCleanup.serializer(), legacy.readText(StandardCharsets.UTF_8))
            }.getOrNull() ?: return
        save(context, pending.enrollment, pending.connectorInstance)
        SecureErase.erase(legacy)
        check(!legacy.exists()) { "legacy push cleanup survived migration" }
    }

    @Serializable
    private data class PendingCleanup(
        val enrollment: Enrollment,
        val connectorInstance: String? = null,
    )

    private fun file(context: Context): File = File(context.noBackupFilesDir, FILE_NAME)

    private const val LEGACY_FILE_NAME = "pending_push_cleanup.json"
}
