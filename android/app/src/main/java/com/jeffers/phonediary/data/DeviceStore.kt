package com.jeffers.phonediary.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * What this device knows about itself after pairing: which family it belongs
 * to, its Ed25519 identity, and the session it signs requests with.
 *
 * Storage caveat, stated plainly because it is a real weakness: this lives in
 * the app's private no-backup directory, protected by the app sandbox and by
 * full-disk encryption. The private key is **not yet wrapped by the Android
 * Keystore**. Keystore wrapping (plus StrongBox where available) is required
 * before release; the storage location is the only thing keeping the key out of
 * backups today.
 */
@Serializable
data class Enrollment(
    val deviceId: String,
    val familyId: String,
    val keyFingerprint: String,
    val publicKeyPem: String,
    val privateKeyPkcs8Base64: String,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAtEpochSeconds: Long = 0,
    val lastSyncAtEpochMillis: Long = 0,
) {
    fun toSession(): Session = Session(
        accessToken = accessToken,
        refreshToken = refreshToken,
        userId = "",
        expiresAtEpochSeconds = expiresAtEpochSeconds,
    )
}

class DeviceStore(context: Context) {

    private val file = File(context.noBackupFilesDir, "device.json")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    fun load(): Enrollment? = runCatching {
        if (!file.exists()) null else json.decodeFromString(Enrollment.serializer(), file.readText())
    }.getOrNull()

    fun save(enrollment: Enrollment) {
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(Enrollment.serializer(), enrollment))
        runCatching { file.setReadable(false, false); file.setReadable(true, true); file.setWritable(true, true) }
    }

    fun markSynced(epochMillis: Long) {
        val current = load() ?: return
        save(current.copy(lastSyncAtEpochMillis = epochMillis))
    }

    fun updateSession(accessToken: String, refreshToken: String?, expiresAt: Long) {
        val current = load() ?: return
        save(current.copy(accessToken = accessToken, refreshToken = refreshToken, expiresAtEpochSeconds = expiresAt))
    }

    fun clear() {
        file.delete()
    }

    fun isEnrolled(): Boolean = load() != null
}
