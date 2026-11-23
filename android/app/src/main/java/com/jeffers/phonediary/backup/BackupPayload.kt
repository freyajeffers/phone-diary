package com.jeffers.phonediary.backup

import kotlinx.serialization.Serializable

/**
 * What a migration actually has to carry.
 *
 * The device identity is the awkward part. The private key on the device is wrapped
 * by a Keystore key, and Keystore entries die with the app's data — so a backup that
 * copied `device.json` verbatim would restore a key nobody can unwrap. Instead the
 * key is unwrapped at export time and carried **only inside the sealed container**,
 * then re-wrapped under the new install's Keystore key on import.
 *
 * Preferences are stored as typed key/value pairs rather than the XML files, because
 * restoring XML behind a running process leaves the in-memory copy stale and the next
 * write silently undoes the restore. Writing through the API keeps both in step.
 */
@Serializable
data class BackupPayload(
    val schema: Int = SCHEMA,
    val packageName: String,
    val versionName: String,
    val createdAt: String,
    val device: BackupDevice? = null,
    val prefs: Map<String, Map<String, BackupPref>> = emptyMap(),
    /** Files outside preferences (noBackupFilesDir extras), base64 by relative name. */
    val extras: Map<String, String> = emptyMap(),
) {
    companion object {
        /** Bumped when the layout changes; import refuses what it cannot read. */
        const val SCHEMA = 1
    }
}

@Serializable
data class BackupDevice(
    val deviceId: String,
    val familyId: String,
    val keyFingerprint: String,
    val publicKeyPem: String,
    /** PKCS#8, base64. Only ever inside the sealed container. */
    val privateKeyPkcs8Base64: String,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAtEpochSeconds: Long = 0,
    val lastSyncAtEpochMillis: Long = 0,
)

/**
 * A preference value with its type kept, because SharedPreferences will happily hand
 * back a String where an Int is expected and the crash lands somewhere unrelated
 * (a `ClassCastException` on the sync path, in this codebase's history).
 */
@Serializable
data class BackupPref(
    val type: String,
    val value: String,
) {
    companion object {
        private const val SEP = "\u0000"

        fun of(raw: Any?): BackupPref? =
            when (raw) {
                is Boolean -> BackupPref("b", raw.toString())
                is Int -> BackupPref("i", raw.toString())
                is Long -> BackupPref("l", raw.toString())
                is Float -> BackupPref("f", raw.toString())
                is String -> BackupPref("s", raw)
                is Set<*> -> BackupPref("ss", raw.filterIsInstance<String>().joinToString(SEP))
                else -> null // a type we do not know is safer to drop than to mistype
            }

        /** @return the value to write back, or null when the entry cannot be trusted. */
        fun decode(pref: BackupPref): Any? =
            runCatching {
                when (pref.type) {
                    "b" -> pref.value.toBooleanStrict()
                    "i" -> pref.value.toInt()
                    "l" -> pref.value.toLong()
                    "f" -> pref.value.toFloat()
                    "s" -> pref.value
                    "ss" ->
                        pref.value
                            .split(SEP)
                            .filter { it.isNotEmpty() }
                            .toSet()
                    else -> null
                }
            }.getOrNull()
    }
}
