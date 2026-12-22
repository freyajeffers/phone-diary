package com.jeffers.phonediary.push

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.db.SecureErase
import com.jeffers.phonediary.security.DeviceKeyVault
import com.jeffers.phonediary.security.VaultDomains
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Stores the current distributor endpoint only as Keystore-wrapped ciphertext.
 *
 * The endpoint is a delivery capability, so WorkManager never receives it as
 * plain input data. The file is in no-backup storage and can be read only by
 * this app while its device wrapping key remains available.
 */
object PushEndpointStore {
    private const val TAG = "PD_PUSH_STORE"
    private const val FILE_NAME = "push-endpoint.json"
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun save(
        context: Context,
        registration: PushRegistration,
    ) {
        val file = file(context)
        file.parentFile?.mkdirs()
        val plaintext = json.encodeToString(PushRegistration.serializer(), registration)
        val ciphertext =
            DeviceKeyVault.seal(
                plaintext.toByteArray(StandardCharsets.UTF_8),
                VaultDomains.PUSH_ENDPOINT,
            )
        file.writeText(ciphertext, StandardCharsets.UTF_8)
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }

    @Synchronized
    fun load(context: Context): PushRegistration? =
        runCatching {
            val file = file(context)
            if (!file.exists()) migrateLegacyFile(context)
            if (!file.exists()) return null
            val opened =
                DeviceKeyVault.openTagged(
                    file.readText(StandardCharsets.UTF_8),
                    VaultDomains.PUSH_ENDPOINT,
                )
            val registration =
                json.decodeFromString(
                    PushRegistration.serializer(),
                    opened.plaintext.toString(StandardCharsets.UTF_8),
                )
            if (opened.legacy) {
                // Written before slots existed: rewritten under this store's label so the
                // endpoint cannot be transplanted into another slot (R12-A2-04).
                runCatching { save(context, registration) }
            }
            registration
        }.onFailure { error ->
            Log.w(TAG, "Could not read the wrapped push endpoint", error)
        }.getOrNull()

    @Synchronized
    fun markPendingUnregistration(context: Context) {
        val current = load(context) ?: return
        save(context, current.copy(pendingUnregistrationId = current.registrationId))
    }

    @Synchronized
    fun clearPendingUnregistrationIfMatches(
        context: Context,
        registrationId: String,
    ): Boolean {
        val current = load(context) ?: return false
        if (current.pendingUnregistrationId != registrationId) return false
        save(context, current.copy(pendingUnregistrationId = null))
        return true
    }

    @Synchronized
    fun clear(context: Context) {
        // Erased, not unlinked: the file holds a wrapped delivery capability, and a
        // delete leaves the ciphertext in the blocks. @Synchronized is this store's lock,
        // the same one save/load take, so no reader sees a half-erased file.
        SecureErase.eraseChecked(file(context))
    }

    private fun migrateLegacyFile(context: Context) {
        val legacy = File(context.noBackupFilesDir, LEGACY_FILE_NAME)
        if (!legacy.exists()) return
        val registration =
            runCatching {
                json.decodeFromString(PushRegistration.serializer(), legacy.readText(StandardCharsets.UTF_8))
            }.getOrNull() ?: return
        save(context, registration)
        SecureErase.erase(legacy)
        check(!legacy.exists()) { "legacy push endpoint survived migration" }
    }

    private fun file(context: Context): File = File(context.noBackupFilesDir, FILE_NAME)

    private const val LEGACY_FILE_NAME = "push_endpoint.json"
}
