package com.jeffers.phonediary.data

import com.jeffers.phonediary.db.CaptureDigest
import com.jeffers.phonediary.db.CaptureRow
import com.jeffers.phonediary.db.ChainLink
import com.jeffers.phonediary.db.DeadLetterRow
import com.jeffers.phonediary.db.EventRow
import com.jeffers.phonediary.db.MetaRow
import com.jeffers.phonediary.db.PolicyRow
import com.jeffers.phonediary.security.Sha256
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Base64
import java.util.Locale

/**
 * Every stored row of this phone's own diary, checked against itself.
 *
 * The Diary page used to show a receipt: a count per category and a list of labels. That
 * answers "what do you know about me" and not "can I check it" -- and the phone's own store
 * is the one copy a child can actually inspect, because it is the only one on a device they
 * hold. This object is the second half: it reads every row of every table, recomputes what
 * can be recomputed, and reports per row what held and what did not.
 *
 * ## What is checked, and what each check can mean
 *
 * - **The payload parses.** A row whose JSON does not decode is a row nothing downstream can
 *   read, and a hash over the same broken bytes would still match.
 * - **The content digest matches.** `payload_sha256` is exactly `sha256` of the stored text,
 *   so the audit recomputes it and compares. A mismatch means the row was edited after it was
 *   written. The collector's `content_hash` is *shown* but never compared: it is that
 *   collector's digest of what it captured, not of the text this table stores.
 * - **The chain links.** Each queue row's link is `sha256(previous link | seq | event_id |
 *   event_type)`. A row whose link does not recompute from its predecessor's was renamed,
 *   duplicated or edited. A row whose predecessor is gone is reported as *unchecked*, not as
 *   broken: a removal leaves a gap in `seq`, and the audit cannot tell who removed the row.
 * - **The signature verifies.** The policy row keeps the envelope and the signature it was
 *   accepted with, and a receipt payload keeps its own. Each is verified here against the
 *   compiled pin (policy) or this phone's enrolled key (receipts) -- never against a key
 *   carried in the row being checked.
 *
 * ## What the chain is not
 *
 * It is a plain hash, not a MAC: someone who can write the database can rewrite the chain
 * from an edited row onward and it will verify. What it catches is the realistic case -- one
 * row edited, one row duplicated, a payload changed under a stale digest -- and what it
 * cannot catch is a full rewrite. That limit is in `docs/HONEST_LIMITS.md` as well, because a
 * green check that implies more than it proves is worse than no check.
 */
object DiaryAudit {
    const val EVENTS_TABLE: String = "events"
    const val CAPTURES_TABLE: String = "captures"
    const val DEAD_LETTERS_TABLE: String = "dead_letters"
    const val POLICY_TABLE: String = "policy"
    const val META_TABLE: String = "meta"

    /** How a row's own bytes came out. */
    enum class Integrity(
        val word: String,
        val glyph: String,
    ) {
        /** Every check this row admits held. */
        INTACT("intact", "\u2713"),

        /** At least one check failed: the row is not what it says it is. */
        BROKEN("broken", "\u2715"),

        /** Nothing could be checked, and the reason is on the row. */
        UNCHECKED("unchecked", "?"),

        /** A row with no content to verify, such as an empty payload. */
        EMPTY("empty", "-"),
    }

    /** How a row's signature came out. */
    enum class Signature(
        val word: String,
    ) {
        /** The Ed25519 signature verified against the pinned key. */
        VERIFIED("verified"),

        /** A signature is present and did not verify. */
        NOT_VERIFIED("not verified"),

        /** No signature is stored on this row. */
        NOT_SIGNED("not signed"),

        /** Signed, but the key that would verify it is not on this phone. */
        KEY_UNKNOWN("key not on this phone"),

        /** Signed, but the row does not carry enough to rebuild what was signed. */
        UNCHECKABLE("cannot check"),
    }

    /** One row of the audit: a table, a key, and every check's answer. */
    data class RowReport(
        val table: String,
        val rowId: String,
        val kind: String,
        val at: Long?,
        val sizeBytes: Int,
        val integrity: Integrity,
        val signature: Signature,
        /** The id of the key a signature answer is about; never key material. */
        val keyId: String,
        /** The stored digest, and the one this audit computed over the same bytes. */
        val storedHash: String?,
        val computedHash: String,
        /** What [computedHash] covers, in words, so a reader can reproduce it. */
        val hashCovers: String,
        /** The chain link stored on this row, the one before it, and what was expected. */
        val link: String?,
        val previousLink: String?,
        val expectedLink: String?,
        /** One plain sentence: the summary a person reads. */
        val sentence: String,
        /** Why it is broken, or empty. */
        val problems: List<String>,
        /** Every column of the row, in the table's own order, name to rendered value. */
        val columns: List<Pair<String, String>>,
        /** Every key of the payload, sorted, rendered verbatim; unknown keys included. */
        val payload: List<Pair<String, String>>,
        /** Payload keys this build's vocabulary does not name. Shown, never dropped. */
        val unknownKeys: List<String> = emptyList(),
    )

    /** Which rows a filter shows. */
    enum class Filter(
        val label: String,
    ) {
        EVERYTHING("Everything"),
        ATTENTION("Needs a look"),
        SIGNED("Signed"),
        EVENTS("Events"),
        DEAD_LETTERS("Set aside"),
        RECEIPTS("Receipts"),
        POLICY("Policy"),
        META("Notes"),
    }

    /** The whole audit: every row, plus the counts the page puts at the top. */
    data class Report(
        val rows: List<RowReport>,
        /** Rows per table, including the tables with no rows. */
        val tableCounts: List<Pair<String, Int>>,
        val generatedAt: Long,
        /** The pinned key ids this build carries; ids only, never key material. */
        val pinnedKeyIds: List<String>,
        /** The device key this phone's own receipts are checked against, by fingerprint. */
        val deviceKeyFingerprint: String,
        /** The first and last queued seq, and the seqs where the chain does not hold. */
        val chainFirst: Long?,
        val chainLast: Long?,
        val chainBreaks: List<Long>,
        val chainGaps: Int,
        /** Rows with no link recorded at all: written before the chain column existed. */
        val chainUnlinked: Int = 0,
    ) {
        val total: Int get() = rows.size
        val broken: Int get() = rows.count { it.integrity == Integrity.BROKEN }
        val unchecked: Int get() = rows.count { it.integrity == Integrity.UNCHECKED }
        val signed: Int get() = rows.count { it.signature == Signature.VERIFIED }
        val notVerified: Int get() = rows.count { it.signature == Signature.NOT_VERIFIED }

        /** True when there is nothing that failed: unchecked rows are not failures. */
        val allIntact: Boolean get() = broken == 0 && notVerified == 0

        /** The summary sentence at the top of the page, and the first line of the export. */
        fun summary(): String {
            val events = rows.filter { it.table == EVENTS_TABLE }
            val intact = events.count { it.integrity != Integrity.BROKEN }
            val brokenEvents = events.count { it.integrity == Integrity.BROKEN }
            val first = chainFirst
            val last = chainLast
            val span = "from #$first to #$last"
            val absent =
                listOfNotNull(
                    chainGaps.takeIf { it > 0 }?.let { "$it gap(s)" },
                    chainUnlinked.takeIf { it > 0 }?.let { "$it row(s) with no link" },
                )
            val chain =
                when {
                    first == null -> "the queue is empty"
                    chainBreaks.size == 1 -> "chain broken at #${chainBreaks.single()}"
                    chainBreaks.size > 1 -> "chain broken at ${chainBreaks.size} rows"
                    absent.isEmpty() -> "chain continuous $span"
                    else -> "chain unbroken, ${absent.joinToString(" and ")}, $span"
                }
            return "${events.size} events, $intact intact, $brokenEvents broken, $chain"
        }

        /** The sentence about everything that is not the queue. */
        fun otherSummary(): String {
            val others = rows.filter { it.table != EVENTS_TABLE }
            val failed = others.count { it.integrity == Integrity.BROKEN || it.signature == Signature.NOT_VERIFIED }
            return "${others.size} other rows, $failed needing a look"
        }

        fun filtered(filter: Filter): List<RowReport> =
            rows.filter { row ->
                when (filter) {
                    Filter.EVERYTHING -> true
                    Filter.ATTENTION -> row.integrity == Integrity.BROKEN || row.signature == Signature.NOT_VERIFIED
                    Filter.SIGNED -> row.signature == Signature.VERIFIED
                    Filter.EVENTS -> row.table == EVENTS_TABLE
                    Filter.DEAD_LETTERS -> row.table == DEAD_LETTERS_TABLE
                    Filter.RECEIPTS -> row.table == CAPTURES_TABLE
                    Filter.POLICY -> row.table == POLICY_TABLE
                    Filter.META -> row.table == META_TABLE
                }
            }
    }

    /** One table's rows, as the audit reads them from the store. */
    data class Snapshot(
        val events: List<EventRow> = emptyList(),
        val captures: List<CaptureRow> = emptyList(),
        val deadLetters: List<DeadLetterRow> = emptyList(),
        val policies: List<PolicyRow> = emptyList(),
        val meta: List<MetaRow> = emptyList(),
    )

    /**
     * The keys the app itself writes into a queued payload.
     *
     * An unknown key is not dropped and not hidden: the audit shows every key it finds and
     * uses this set only to mark which ones are this build's vocabulary and which are not.
     */
    /**
     * The top-level keys of a serialized [DeviceEvent] envelope stored in `events.payload`
     * and `dead_letters.payload`.
     */
    val KNOWN_ENVELOPE_KEYS: Set<String> =
        setOf(
            "event_id",
            "event_type",
            "schema_version",
            "observed_at",
            "recorded_at",
            "timezone",
            "status",
            "source",
            "consent_category",
            "consent_version",
            "policy_revision",
            "payload",
            "local_seq",
        )

    val KNOWN_PAYLOAD_KEYS: Set<String> =
        setOf(
            "package",
            "notification_key",
            "group_key",
            "id",
            "tag",
            "posted_at_ms",
            "when_ms",
            "category",
            "channel_id",
            "priority",
            "importance",
            "visibility",
            "number",
            "is_ongoing",
            "is_clearable",
            "actions",
            "title",
            "text",
            "big_text",
            "sub_text",
            "consent_category",
            "content_hash",
            "package_name",
            "label",
            "screen_text",
            "truncated",
            "snapshot",
            "screen_snapshot",
            "evicted",
            "kept",
            "local_seq",
            "observed_at",
            "signed_event_id",
            "signature",
            "key_fingerprint",
            "count",
            "event_ids",
            "event_types",
            "security_events",
            "digest",
            "capability",
            "capture_monotonic",
            "duration_seconds",
            "budget_seconds",
            "used_seconds",
            "paused",
            "call_type",
            "direction",
            "address",
            "peer_hash",
            "occurred_at",
            "initiated_by",
            "sha256",
            "bytes",
            "status",
            "source",
            "failed_revision",
            "restored_revision",
            "reason",
            "file_name",
            "relative_path",
            "size_bytes",
            "mime_type",
            "modified_at",
            "is_directory",
            "action",
        )

    /**
     * Audits [snapshot] as of [now].
     *
     * Pure apart from two reads it does not own: the pinned policy keys ([pinnedKeys]) and
     * this phone's own public key ([deviceKeyPem]). Both are passed in, so the whole decision
     * is a function of the database contents and a test can hand it a tampered row.
     */
    fun audit(
        snapshot: Snapshot,
        now: Long,
        deviceKeyPem: String? = null,
        pinnedKeys: Map<String, String> = PinnedSigningKeys.all(),
    ): Report {
        val chain = Chain(snapshot.events)
        val rows =
            buildList {
                snapshot.events.forEach { add(event(it, chain)) }
                snapshot.deadLetters.forEach { add(deadLetter(it, deviceKeyPem)) }
                snapshot.captures.forEach { add(capture(it)) }
                snapshot.policies.forEach { add(policy(it, pinnedKeys)) }
                snapshot.meta.forEach { add(meta(it)) }
            }
        return Report(
            rows = rows,
            tableCounts =
                listOf(
                    EVENTS_TABLE to snapshot.events.size,
                    DEAD_LETTERS_TABLE to snapshot.deadLetters.size,
                    CAPTURES_TABLE to snapshot.captures.size,
                    POLICY_TABLE to snapshot.policies.size,
                    META_TABLE to snapshot.meta.size,
                ),
            generatedAt = now,
            pinnedKeyIds = pinnedKeys.keys.sorted(),
            deviceKeyFingerprint = deviceKeyPem?.let(::fingerprint) ?: "",
            chainFirst = snapshot.events.firstOrNull()?.seq,
            chainLast = snapshot.events.lastOrNull()?.seq,
            chainBreaks = chain.breaks,
            chainGaps = chain.gaps,
            chainUnlinked = chain.unlinked,
        )
    }

    /**
     * The queue's links, in one pass over the whole table.
     *
     * A row is *linked* when its stored link equals the one recomputed from the previous
     * stored row's link and its own identity. The first row of a run is the *start*: there is
     * nothing before it to check against, because the queue drains from the front by design
     * ([com.jeffers.phonediary.db.EventDao.deleteOldest]) -- saying "broken" there would
     * accuse every row of a queue that has ever uploaded anything. A row whose predecessor is
     * missing from the sequence is *unchecked* for the same reason: the gap proves a row was
     * removed, not who removed it.
     */
    class Chain(
        rows: List<EventRow>,
    ) {
        /** seq -> what could be said about that row's link. */
        private val links: Map<Long, Link> = walk(rows)

        /** The seqs whose link does not recompute from the row before them, in order. */
        val breaks: List<Long> = links.filterValues { link -> link.state == LinkState.BROKEN }.keys.sorted()

        /** How many sequence gaps there are: rows that are no longer in the table. */
        val gaps: Int = walkGaps(rows)

        /** How many rows carry no link at all: written before the column existed. */
        val unlinked: Int = links.values.count { link -> link.state == LinkState.UNLINKED }

        fun of(seq: Long): Link? = links[seq]

        enum class LinkState(
            val word: String,
        ) {
            /** The link recomputes from the row before it. */
            LINKED("linked"),

            /** The first row of a run: nothing to check it against. */
            START("start of the chain"),

            /** A row before it is gone, so its link cannot be checked. */
            UNCHECKED("cannot check"),

            /** This row has no link stored: it was written before the column existed. */
            UNLINKED("no link recorded"),

            /** It does not recompute: the row or the one before it was changed. */
            BROKEN("broken"),
        }

        /** One row's answer: the link before it, the one stored, the one expected. */
        data class Link(
            val previousLink: String?,
            val link: String?,
            val expectedLink: String?,
            val state: LinkState,
        )

        private companion object {
            /** How many rows are missing from the sequence: each gap is one removed row. */
            fun walkGaps(rows: List<EventRow>): Int =
                rows
                    .zipWithNext { before, after -> (after.seq - before.seq - 1).toInt() }
                    .sum()

            fun walk(rows: List<EventRow>): Map<Long, Link> {
                val out = LinkedHashMap<Long, Link>(rows.size)
                var previous: EventRow? = null
                // False once a row with no link is seen: every link after it was computed
                // over a value that is no longer there, so they cannot be checked -- only
                // reported as unchecked. A *gap* does not clear this: the row after a
                // removed one still names a predecessor that exists.
                var chainKnown = true
                for (row in rows) {
                    val before = previous
                    val expected =
                        if (chainKnown) before?.let { last -> ChainLink.next(last.chainHash, row) } else null
                    val state =
                        when {
                            before == null && row.chainHash == null -> LinkState.UNLINKED
                            before == null -> LinkState.START
                            !chainKnown -> LinkState.UNCHECKED
                            before.seq + 1 != row.seq -> LinkState.UNCHECKED
                            row.chainHash == null -> LinkState.UNLINKED
                            expected == row.chainHash -> LinkState.LINKED
                            else -> LinkState.BROKEN
                        }
                    if (row.chainHash == null) chainKnown = false
                    out[row.seq] =
                        Link(
                            previousLink = before?.chainHash,
                            link = row.chainHash,
                            expectedLink = expected,
                            state = state,
                        )
                    previous = row
                }
                return out
            }
        }
    }

    /** The collector's content hash, recomputed over any text (a helper for details). */
    fun sha256(text: String): String = Sha256.hex(text)

    /** The SHA-256 of a PEM's DER bytes, group-separated: what names a key without printing it. */
    fun fingerprint(pem: String): String =
        runCatching {
            val body =
                pem
                    .lineSequence()
                    .filterNot { line -> line.startsWith("-----") }
                    .joinToString(separator = "") { line -> line.trim() }
            Sha256.hex(Base64.getDecoder().decode(body)).chunked(8).joinToString(":")
        }.getOrDefault("")

    // -----------------------------------------------------------------------------------------
    // One row per table
    // -----------------------------------------------------------------------------------------

    /**
     * The collector's own content hash, labelled as what it is.
     *
     * It is shown because it is part of the row, and it is never compared: it is the
     * collector's digest of what it captured (a short prefix for a notification, a hash over
     * text plus snapshot for a screen), not a digest of the text this table stores. Saying so
     * beside the value is what stops a reader from treating it as the checkable one.
     */
    private fun contentHashLine(contentHash: String?): String =
        contentHash?.let { hash ->
            "$hash (the collector's digest of what it captured; not recomputable from this row)"
        } ?: "(none)"

    /**
     * A key named by its fingerprint, never printed.
     *
     * The policy row's `signing_key_pem` is a public key, so this is not a secret -- but a
     * screen that dumps a PEM teaches a reader nothing and invites them to compare 400
     * characters by eye. The fingerprint is the part a person can actually check against a
     * number a parent read out, and it is the same [fingerprint] the pinned ids use.
     */
    private fun redactKey(pem: String?): String {
        if (pem.isNullOrBlank()) return "(none)"
        return "present, fingerprint ${fingerprint(pem)}"
    }

    private fun event(
        row: EventRow,
        chain: Chain,
    ): RowReport {
        val parsed = DiaryPayload.parse(row.payload)
        val computed = sha256(row.payload)
        val link = chain.of(row.seq)
        val problems =
            buildList {
                if (parsed is DiaryPayload.Parsed.Broken) add("the payload is not readable JSON: ${parsed.reason}")
                if (row.payloadSha256 != null && row.payloadSha256 != computed) {
                    add("the stored content digest does not match the payload")
                }
                if (link?.state == Chain.LinkState.BROKEN) add("the chain link does not match the row before it")
            }
        val integrity =
            when {
                problems.isNotEmpty() -> Integrity.BROKEN
                row.payload.isBlank() -> Integrity.EMPTY
                row.payloadSha256 == null ||
                    link?.state == Chain.LinkState.UNCHECKED ||
                    link?.state == Chain.LinkState.UNLINKED -> Integrity.UNCHECKED
                else -> Integrity.INTACT
            }
        val readable = parsed as? DiaryPayload.Parsed.Object
        val inspected = inspectPayload(readable)
        val at = readable?.instant("observed_at")
        val app = inspected.app
        val sentence = eventSentence(row, at, app, integrity, link?.state)
        return RowReport(
            table = EVENTS_TABLE,
            rowId = "#${row.seq}",
            kind = row.eventType,
            at = at,
            sizeBytes = row.payload.toByteArray(Charsets.UTF_8).size,
            integrity = integrity,
            signature = Signature.NOT_SIGNED,
            keyId = "",
            storedHash = row.payloadSha256,
            computedHash = computed,
            hashCovers = "the payload text, exactly as stored, as UTF-8 (sha256)",
            link = row.chainHash,
            previousLink = link?.previousLink,
            expectedLink = link?.expectedLink,
            sentence = sentence,
            problems = problems,
            columns =
                listOf(
                    "seq" to row.seq.toString(),
                    "event_id" to row.eventId,
                    "event_type" to row.eventType,
                    "notification_key" to (row.notificationKey ?: "(none)"),
                    "content_hash" to contentHashLine(row.contentHash),
                    "payload" to row.payload,
                    "payload_sha256" to (row.payloadSha256 ?: "(not recorded)"),
                    "chain_hash" to (row.chainHash ?: "(not recorded)"),
                ),
            payload = inspected.entries,
            unknownKeys = inspected.unknownKeys,
        )
    }

    /**
     * One event's sentence: when, what, where, and how it came out.
     *
     * Split from [event] because the row builder is at detekt's complexity budget, and this
     * is the half a reader reads -- the state words are the same ones the badges show, so
     * the sentence and the badges cannot say different things.
     */
    private fun eventSentence(
        row: EventRow,
        at: Long?,
        app: String,
        integrity: Integrity,
        link: Chain.LinkState?,
    ): String =
        buildString {
            append(if (at != null) "Recorded ${stamp(at)}" else "Recorded")
            append(" -- ")
            append(CaptureLog.word(row.eventType))
            if (app.isNotBlank()) append(" in $app")
            append(" -- ")
            when {
                integrity == Integrity.BROKEN -> append("something is wrong")
                link == Chain.LinkState.BROKEN -> append("not chained")
                link == Chain.LinkState.UNCHECKED -> append("a row before it is missing")
                link == Chain.LinkState.UNLINKED -> append("has no chain link recorded")
                integrity == Integrity.UNCHECKED -> append("has no digest to compare")
                integrity == Integrity.EMPTY -> append("empty")
                else -> append("intact and chained")
            }
        }

    private fun deadLetter(
        row: DeadLetterRow,
        deviceKeyPem: String?,
    ): RowReport {
        val parsed = DiaryPayload.parse(row.payload)
        val computed = sha256(row.payload)
        val problems =
            buildList {
                if (parsed is DiaryPayload.Parsed.Broken) add("the payload is not readable JSON: ${parsed.reason}")
                if (row.eventId.isBlank()) add("the row has no event id")
                if (row.payloadSha256 != null && row.payloadSha256 != computed) {
                    add("the stored payload digest does not match the payload")
                }
            }
        val readable = parsed as? DiaryPayload.Parsed.Object
        val inspected = inspectPayload(readable)
        val signature = readable?.json?.let { payload -> DiarySignatures.receipt(payload, deviceKeyPem) }
        return RowReport(
            table = DEAD_LETTERS_TABLE,
            rowId = "#${row.seq}",
            kind = row.eventType,
            at = readable?.instant("observed_at"),
            sizeBytes = row.payload.toByteArray(Charsets.UTF_8).size,
            integrity =
                when {
                    problems.isNotEmpty() -> Integrity.BROKEN
                    row.payloadSha256 == null -> Integrity.UNCHECKED
                    else -> Integrity.INTACT
                },
            signature = signature?.answer ?: Signature.NOT_SIGNED,
            keyId = signature?.keyId.orEmpty(),
            storedHash = row.payloadSha256,
            computedHash = computed,
            hashCovers = "the payload text, exactly as stored, as UTF-8 (sha256)",
            link = null,
            previousLink = null,
            expectedLink = null,
            sentence =
                "Set aside -- ${CaptureLog.word(row.eventType)} -- " +
                    if (problems.isEmpty()) "kept on this phone" else "something is wrong",
            problems = problems,
            columns =
                listOf(
                    "seq" to row.seq.toString(),
                    "event_id" to row.eventId,
                    "event_type" to row.eventType,
                    "observed_at" to row.observedAt,
                    "local_seq" to (row.localSeq?.toString() ?: "(none)"),
                    "quarantined_at" to row.quarantinedAt.toString(),
                    "security" to row.security.toString(),
                    "payload" to row.payload,
                    "payload_sha256" to (row.payloadSha256 ?: "(not recorded)"),
                ),
            payload = inspected.entries,
            unknownKeys = inspected.unknownKeys,
        )
    }

    private data class InspectedPayload(
        val entries: List<Pair<String, String>>,
        val unknownKeys: List<String>,
        val app: String,
    )

    /**
     * Unwraps a serialized [DeviceEvent] envelope so outer keys are checked against
     * [KNOWN_ENVELOPE_KEYS] and nested `payload.*` keys are checked against [KNOWN_PAYLOAD_KEYS].
     * Flat payloads (legacy rows or test fixtures) keep their direct [KNOWN_PAYLOAD_KEYS] check.
     */
    private fun inspectPayload(readable: DiaryPayload.Parsed.Object?): InspectedPayload {
        if (readable == null) return InspectedPayload(emptyList(), emptyList(), "")
        val json = readable.json
        val inner = json["payload"] as? JsonObject
        val isEnvelope = inner != null && ("event_id" in json || "event_type" in json)
        if (!isEnvelope) {
            val app = readable.text("package") ?: readable.text("package_name") ?: ""
            val unknown = readable.entries.map { it.first }.filterNot { it in KNOWN_PAYLOAD_KEYS }.sorted()
            return InspectedPayload(readable.entries, unknown, app)
        }
        val innerObj = inner!!
        val innerParsed = DiaryPayload.Parsed.Object(innerObj, emptyList())
        val app =
            innerParsed.text("package")
                ?: innerParsed.text("package_name")
                ?: readable.text("package")
                ?: readable.text("package_name")
                ?: ""
        val entries =
            buildList {
                readable.entries.forEach { (key, value) ->
                    if (key != "payload" || innerObj.isEmpty()) add(key to value)
                }
                innerObj.entries.forEach { (innerKey, innerValue) ->
                    add("payload.$innerKey" to DiaryPayload.render(innerValue))
                }
            }.sortedBy { it.first }
        val unknownOuter = json.keys.filterNot { it in KNOWN_ENVELOPE_KEYS }
        val unknownInner = innerObj.keys.filterNot { it in KNOWN_PAYLOAD_KEYS }.map { "payload.$it" }
        return InspectedPayload(entries, (unknownOuter + unknownInner).sorted(), app)
    }

    private fun capture(row: CaptureRow): RowReport {
        val computed = CaptureDigest.of(row)
        val problems =
            if (row.digest != null && row.digest != computed) {
                listOf("the stored digest does not match this line")
            } else {
                emptyList()
            }
        return RowReport(
            table = CAPTURES_TABLE,
            rowId = "#${row.seq}",
            kind = row.type,
            at = row.recordedAt,
            sizeBytes = row.label.toByteArray(Charsets.UTF_8).size,
            integrity =
                when {
                    problems.isNotEmpty() -> Integrity.BROKEN
                    row.digest == null -> Integrity.UNCHECKED
                    else -> Integrity.INTACT
                },
            signature = Signature.NOT_SIGNED,
            keyId = "",
            storedHash = row.digest,
            computedHash = computed,
            hashCovers = CaptureDigest.COVERS,
            link = null,
            previousLink = null,
            expectedLink = null,
            sentence = "${stamp(row.recordedAt)} -- ${CaptureLog.word(row.type)} -- ${row.label}",
            problems = problems,
            columns =
                listOf(
                    "seq" to row.seq.toString(),
                    "recorded_at" to row.recordedAt.toString(),
                    "type" to row.type,
                    "label" to row.label,
                    "digest" to (row.digest ?: "(not recorded)"),
                ),
            payload = emptyList(),
        )
    }

    private fun policy(
        row: PolicyRow,
        pinnedKeys: Map<String, String>,
    ): RowReport {
        val computed = sha256(row.canonical)
        val check = DiarySignatures.policy(row, pinnedKeys)
        val problems =
            buildList {
                if (check.answer == Signature.NOT_VERIFIED) add(check.reason.orEmpty())
                if (row.body != row.canonical) add("the stored body is not the policy that was signed")
            }
        return RowReport(
            table = POLICY_TABLE,
            rowId = "#${row.id}",
            kind = "policy revision ${row.revision}",
            at = row.appliedAt,
            sizeBytes = row.canonical.toByteArray(Charsets.UTF_8).size,
            integrity = if (problems.isEmpty()) Integrity.INTACT else Integrity.BROKEN,
            signature = check.answer,
            keyId = row.keyId,
            storedHash = null,
            computedHash = computed,
            hashCovers = "the canonical policy body, exactly as stored, as UTF-8 (sha256)",
            link = null,
            previousLink = null,
            expectedLink = null,
            sentence =
                "Policy revision ${row.revision} -- ${check.answer.word}" +
                    (check.reason?.let { reason -> ": $reason" } ?: ""),
            problems = problems,
            columns =
                listOf(
                    "id" to row.id.toString(),
                    "revision" to row.revision.toString(),
                    "key_id" to row.keyId,
                    "signing_key_pem" to redactKey(row.signingKeyPem),
                    "canonical" to row.canonical,
                    "body" to row.body,
                    "applied_at" to row.appliedAt.toString(),
                    "signed_payload" to (row.signedPayload ?: "(none)"),
                    "signature" to (row.signature ?: "(none)"),
                    "envelope_version" to row.envelopeVersion.toString(),
                ),
            payload = emptyList(),
        )
    }

    private fun meta(row: MetaRow): RowReport {
        val computed = sha256(row.name + "\u0000" + row.value)
        return RowReport(
            table = META_TABLE,
            rowId = row.name,
            kind = "note",
            at = null,
            sizeBytes = row.value.toByteArray(Charsets.UTF_8).size,
            integrity = Integrity.INTACT,
            signature = Signature.NOT_SIGNED,
            keyId = "",
            storedHash = null,
            computedHash = computed,
            hashCovers = "name and value joined by U+0000, as UTF-8 (sha256)",
            link = null,
            previousLink = null,
            expectedLink = null,
            sentence = "${row.name}: ${row.value}",
            problems = emptyList(),
            columns = listOf("name" to row.name, "value" to row.value),
            payload = emptyList(),
        )
    }
}

/**
 * A clock time for a sentence, in the reader's own format.
 *
 * `HH:mm` would be a decision about who reads this app smuggled into a mask, and the i18n
 * contract test fails a main source that contains one. This is the locale's short time,
 * resolved through [DateTimeFormatter] rather than hard-coded, in the phone's zone: the
 * child reads their own phone.
 *
 * File-level rather than a member of [DiaryAudit] because it is a formatter, not part of the
 * audit's vocabulary, and the object is at detekt's function budget.
 */
private fun stamp(millis: Long): String =
    DateTimeFormatter
        .ofLocalizedTime(FormatStyle.SHORT)
        .withLocale(Locale.getDefault())
        .format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
