package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.MetaRow
import com.jeffers.phonediary.db.SecureErase
import java.io.File

/**
 * Where the SMS and call-log collectors keep their composite cursor (R7-06).
 *
 * The cursor is the fact that says "nothing before this has been missed", so it belongs in
 * the encrypted store with the diary and the policy — not in a plaintext SharedPreferences
 * file an extractor could rewind to replay messages or move forward to skip them.
 *
 * The interface keeps the cursor arithmetic testable without a database; production uses
 * [SqlCipherCommsWatermarkStore], which opens the same DiaryDatabase the queue lives in.
 */
interface CommsWatermarkStore {
    fun value(name: String): String?

    fun put(values: Map<String, String>)

    companion object {
        fun forContext(context: Context): CommsWatermarkStore = SqlCipherCommsWatermarkStore(context.applicationContext)
    }
}

/** SQLCipher `meta` rows: ciphertext on disk under the Keystore-wrapped database key. */
class SqlCipherCommsWatermarkStore(
    context: Context,
) : CommsWatermarkStore {
    private val appContext = context.applicationContext

    override fun value(name: String): String? =
        runCatching {
            val database = DiaryDatabase.get(appContext)
            migrateLegacyPreferences(database)
            database.meta().value(name)
        }.onFailure { error ->
            Log.w(TAG, "comms watermark read unavailable: ${error.javaClass.simpleName}")
        }.getOrNull()

    override fun put(values: Map<String, String>) {
        runCatching {
            val database = DiaryDatabase.get(appContext)
            migrateLegacyPreferences(database)
            database.runInTransaction(
                Runnable {
                    values.forEach { (name, value) -> database.meta().put(MetaRow(name, value)) }
                },
            )
        }.onFailure { error ->
            Log.w(TAG, "comms watermark write unavailable: ${error.javaClass.simpleName}")
        }
    }

    private fun migrateLegacyPreferences(database: com.jeffers.phonediary.db.PhoneDiaryDatabase) {
        val legacy = appContext.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val values = legacy.all.mapValues { (_, value) -> value.toString() }
        if (values.isEmpty()) return
        database.runInTransaction(
            Runnable { values.forEach { (name, value) -> database.meta().put(MetaRow(name, value)) } },
        )
        check(legacy.edit().clear().commit()) { "could not clear legacy comms watermark" }
        SecureErase.erase(File(appContext.applicationInfo.dataDir, "shared_prefs/$LEGACY_PREFS.xml"))
        check(!File(appContext.applicationInfo.dataDir, "shared_prefs/$LEGACY_PREFS.xml").exists()) {
            "legacy comms watermark survived migration"
        }
    }

    private companion object {
        const val TAG = "PD_COMMS"
        const val LEGACY_PREFS = "pd_comms_watermark"
    }
}

/**
 * The composite cursor advance, as one pure function (R7-06).
 *
 * `(DATE, _ID)` is the identity that does not repeat when two messages share a millisecond,
 * and crisis lines advance it too — a dropped hotline message must not leave the cursor
 * pointing before a message that will be read again on every sync.
 */
fun advanceCommsWatermark(
    lastDateMs: Long,
    lastId: Long,
    dateMs: Long,
    rowId: Long,
): Pair<Long, Long> =
    if (dateMs > lastDateMs || (dateMs == lastDateMs && rowId > lastId)) {
        dateMs to rowId
    } else {
        lastDateMs to lastId
    }
