package com.jeffers.phonediary.db

import com.jeffers.phonediary.security.Sha256

/**
 * The writes that keep a row's own digests and the queue's chain true.
 *
 * Every writer in the app goes through one of these rather than through a bare
 * [EventDao.insert], because the difference between a chained row and an inserted one is not
 * visible at the call site: a row written without its link is a row the audit will report as
 * a gap, and a row whose payload is rewritten without its digest is a row the audit will
 * report as tampered. One door, so neither can happen by forgetfulness.
 *
 * ## The chain covers content
 *
 * A link is `sha256(previous link | seq | event_id | event_type | payload_sha256)`. It has to
 * cover the content, or `payload_sha256` would be a number an editor could change along with
 * the payload it describes. The complication is that a notification update legitimately
 * rewrites a queued row in place ([EventDao.replace]) -- so [replaceContent] re-links that row
 * *and every row after it*, which is what an append-only chain does when an earlier entry is
 * amended: the amendment is written, not hidden. A reader can therefore still trust the rule
 * "a link that recomputes means nothing before it was changed since it was written".
 */
object DiaryWrites {
    /**
     * Appends [row] and returns it with its allocated seq, content digest and link written.
     *
     * The link is computed inside the transaction over the previous row's stored link, so two
     * writers cannot both chain onto the same predecessor: the transaction serialises them and
     * the second reads the first's link.
     */
    fun append(
        database: PhoneDiaryDatabase,
        row: EventRow,
    ): EventRow =
        database.runInTransaction<EventRow> {
            val previous = database.audit().lastEventChain()
            val seq = database.events().insert(row.copy(payloadSha256 = Sha256.hex(row.payload)))
            val stored = row.copy(seq = seq, payloadSha256 = Sha256.hex(row.payload))
            val link = ChainLink.next(previous, stored)
            database.audit().setEventChain(seq, link)
            stored.copy(chainHash = link)
        }

    /**
     * Rewrites a queued row's content in place and re-links it and everything after it.
     *
     * This is [EventDao.replace]'s legitimate use -- a chat notification that changed --
     * with the consequence written down: the row keeps its identity (so the row after it
     * still names the same predecessor), and the tail is re-chained because every link past
     * this one was computed over the content that just changed. The alternative, leaving the
     * tail stale, would make an ordinary message look exactly like a tampered queue.
     */
    fun replaceContent(
        database: PhoneDiaryDatabase,
        seq: Long,
        eventType: String,
        contentHash: String?,
        payload: String,
    ) {
        database.runInTransaction {
            database.events().replace(seq, eventType, contentHash, payload)
            database.audit().setEventPayloadHash(seq, Sha256.hex(payload))
            relinkFrom(database, seq)
        }
    }

    /** Records a receipt line with its digest, so the child's own list is checkable later. */
    fun recordCapture(
        database: PhoneDiaryDatabase,
        row: CaptureRow,
    ) {
        database.runInTransaction {
            database.captures().insert(row.copy(digest = CaptureDigest.of(row)))
        }
    }

    /** Sets a refused event aside on the shelf with its payload digest kept. */
    fun shelveDeadLetter(
        database: PhoneDiaryDatabase,
        row: DeadLetterRow,
    ): Long =
        database.runInTransaction<Long> {
            database.deadLetters().insert(row.copy(payloadSha256 = Sha256.hex(row.payload)))
        }

    /**
     * Rewrites the links of [from] and every row after it.
     *
     * The predecessor of [from] is unchanged (its identity and content are not), so the walk
     * starts there and only the rows from [from] onward need a new link.
     */
    private fun relinkFrom(
        database: PhoneDiaryDatabase,
        from: Long,
    ) {
        val dao = database.audit()
        var previous = dao.chainBefore(from)
        dao.rowsFrom(from).forEach { row ->
            val link = ChainLink.next(previous, row)
            dao.setEventChain(row.seq, link)
            previous = link
        }
    }
}
