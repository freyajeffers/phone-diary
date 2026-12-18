package com.jeffers.phonediary.backup

import kotlinx.serialization.Serializable

/**
 * What a migration actually has to carry.
 *
 * **Settings, not key material** (R3-01). The container is sealed with a key Supabase holds,
 * and a backup file lives in whatever storage the family chose — so anything inside it is
 * readable by the server that can release that key plus the file. Carrying the device's
 * Ed25519 private key in there made the phone's identity a thing the server could obtain, which
 * is precisely what the identity exists to prevent: a compromised server could sign an upload
 * as this child.
 *
 * The private key therefore never leaves the hardware binding. A restored phone comes back with
 * its settings, its receipt and its preferences, and re-establishes its identity by pairing —
 * the same step it was going to perform anyway, because the export clears the local state
 * afterwards. The identity fields that remain are public: the key fingerprint and the public
 * key, which the parent's portal already shows.
 *
 * Preferences are stored as typed key/value pairs rather than the XML files, because restoring
 * XML behind a running process leaves the in-memory copy stale and the next write silently
 * undoes the restore. Writing through the API keeps both in step.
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
        /**
         * Bumped when the layout changes; import refuses what it cannot read.
         *
         * 3 removed the session tokens from [BackupDevice]. The server holds them and hands them out
         * when it renews them; a backup is a file the family chose where to keep, so a token in it
         * would be a live credential in a place the owner does not control. Schema 2 still imports;
         * its token fields are read but never used, because restore never writes an enrollment and
         * the phone pairs again with a fresh key.
         *
         * 2 removed the private key from [BackupDevice]. A schema-1 file still imports — its key field
         * is simply ignored — so a backup written by the previous release does not become unreadable,
         * while a file written now cannot be read by a build that would expect the key in it.
         */
        const val SCHEMA = 3
    }
}

@Serializable
data class BackupDevice(
    val deviceId: String,
    val familyId: String,
    /** Public half only: what the portal already displays. */
    val keyFingerprint: String,
    val publicKeyPem: String,
    /**
     * The session, if this file still carries one.
     *
     * New backups (schema 3) leave this null: the server owns the session and re-issues it,
     * and a backup is a file the family chooses where to keep. A schema-2 file may still
     * carry a token, and restore ignores it because it never writes an enrollment — the
     * phone pairs again with a fresh key, which is what an export was preparing for.
     */
    val accessToken: String? = null,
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
