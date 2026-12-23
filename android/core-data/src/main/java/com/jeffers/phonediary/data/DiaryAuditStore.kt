package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase

/**
 * The audit of this phone's own store, read from it.
 *
 * [DiaryAudit] is the whole decision and takes plain rows, so it can be tested without a
 * database. This is the one thing it cannot do for itself: read every table. Kept separate
 * so the reader is the only part that needs a store, and so the page and a future export job
 * share the same read rather than each writing their own queries.
 *
 * Nothing here writes. The audit is a read of the child's own rows on the child's own phone;
 * no network call is made and nothing leaves the device except an export the child starts.
 */
class DiaryAuditStore private constructor(
    private val database: PhoneDiaryDatabase?,
    private val appContext: Context?,
) {
    constructor(context: Context) : this(null, context.applicationContext)

    constructor(database: PhoneDiaryDatabase) : this(database, null)

    /** Every row of every table, in a fixed order. */
    fun snapshot(): DiaryAudit.Snapshot {
        val db = requireDatabase()
        return DiaryAudit.Snapshot(
            events = db.audit().events(),
            captures = db.audit().captures(),
            deadLetters = db.audit().deadLetters(),
            policies = db.audit().policies(),
            meta = db.audit().meta(),
        )
    }

    /**
     * The audit of the store as it is now.
     *
     * [deviceKeyPem] is this phone's own public key, so a receipt this phone signed can be
     * checked. It is passed in rather than read here: the enrollment belongs to the app, and
     * a null key is a legitimate answer ("not paired"), which reports receipts as signed by a
     * key this phone does not have rather than as verified.
     */
    fun report(
        now: Long = System.currentTimeMillis(),
        deviceKeyPem: String? = null,
    ): DiaryAudit.Report = DiaryAudit.audit(snapshot(), now, deviceKeyPem, PinnedSigningKeys.all())

    private fun requireDatabase(): PhoneDiaryDatabase =
        database ?: DiaryDatabase.get(checkNotNull(appContext) { "DiaryAuditStore has neither a store nor a context" })
}
