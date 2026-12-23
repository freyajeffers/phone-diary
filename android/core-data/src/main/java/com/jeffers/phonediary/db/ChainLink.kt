package com.jeffers.phonediary.db

import com.jeffers.phonediary.security.Sha256

/**
 * The queue's chain: one link per row, each over the link before it.
 *
 * A link is `sha256(previous link | seq | event_id | event_type | payload_sha256)`: the row's
 * identity, its position in the queue and its content digest. All three parts matter, and
 * each covers a different failure.
 *
 *  - **`seq`** makes a removed, duplicated or reordered row change every link after it.
 *  - **`event_id`** makes a renamed row change its own.
 *  - **`payload_sha256`** is what makes the content digest trustworthy: without it, an editor
 *    could change a payload *and* its digest and the pair would still agree. With it, the
 *    digest is inside something the next link depends on.
 *
 * The complication is the legitimate in-place update: a chat notification rewrites a queued
 * row many times ([EventDao.replace]), and an append-only chain over content would break on
 * every ordinary message. [DiaryWrites.replaceContent] answers that by re-linking the row and
 * the tail after it inside one transaction -- the amendment is written, not hidden -- so the
 * rule a reader relies on stays exact: *if every link recomputes, no row was changed after it
 * was written except by the store itself, which rewrote the links too.*
 *
 * [GENESIS] is the link in front of the first row, so the first row is not a special case in
 * the arithmetic. It is a plain hash, not a MAC: someone who can write the database can
 * rewrite the chain from an edited row onward. It catches the realistic case (one row edited,
 * one removed, a payload swapped under a stale digest), not a full rewrite, and
 * `docs/HONEST_LIMITS.md` says so.
 */
object ChainLink {
    /** The link in front of the first row ever written. */
    const val GENESIS: String = "genesis"

    /**
     * What a link covers, in the words the audit shows beside it.
     *
     * A link is over the row *before* it as much as over the row itself, so a reader
     * reproducing one by hand needs both numbers.
     */
    const val COVERS: String =
        "the link before it, the row number, the event id, the event type and the content digest, joined by U+0000"

    /** The link a row gets, given the link before it. */
    fun next(
        previous: String?,
        seq: Long,
        eventId: String,
        eventType: String,
        payloadSha256: String?,
    ): String =
        Sha256.hex(
            (previous ?: GENESIS) + "\u0000" + seq + "\u0000" + eventId + "\u0000" + eventType +
                "\u0000" + (payloadSha256 ?: ""),
        )

    /** [next] with the row's own fields, for the writer that has one. */
    fun next(
        previous: String?,
        row: EventRow,
    ): String = next(previous, row.seq, row.eventId, row.eventType, row.payloadSha256)
}
