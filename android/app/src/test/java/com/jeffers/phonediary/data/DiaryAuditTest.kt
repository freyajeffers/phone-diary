package com.jeffers.phonediary.data

import com.jeffers.phonediary.db.CaptureRow
import com.jeffers.phonediary.db.ChainLink
import com.jeffers.phonediary.db.DeadLetterRow
import com.jeffers.phonediary.db.EventRow
import com.jeffers.phonediary.db.MetaRow
import com.jeffers.phonediary.db.PolicyRow
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.PolicyEnvelope
import com.jeffers.phonediary.security.Sha256
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyPair
import java.security.PublicKey
import java.util.Base64

/**
 * The Diary page's audit, as arithmetic rather than as prose.
 *
 * The audit is the one part of this app whose whole value is that it is not taken on trust:
 * it recomputes a hash, re-walks a chain and re-verifies a signature, and reports each row.
 * These tests hand it rows they built themselves -- known-good ones and deliberately tampered
 * ones -- and assert the tampered row is the one reported, with its id. A check that cannot
 * fail is worse than no check, so every "intact" assertion has a "broken" twin beside it.
 *
 * Robolectric only because the signature checks reach for a JCE provider; the audit itself is
 * pure Kotlin over plain data.
 */
@RunWith(RobolectricTestRunner::class)
class DiaryAuditTest {
    // ------------------------------------------------------------------------ 1. every row

    @Test
    fun `every row of every table appears in the audit`() {
        val snapshot =
            DiaryAudit.Snapshot(
                events = listOf(queued(seq = 1, id = "e1")),
                captures = listOf(CaptureRow(seq = 1, recordedAt = 1_000L, type = "NOTIFICATION_POSTED", label = "Messages")),
                deadLetters = listOf(letter(seq = 1, id = "d1")),
                policies = listOf(policyRow()),
                meta = listOf(MetaRow("event_local_seq", "7")),
            )

        val report = DiaryAudit.audit(snapshot, now = 0L)

        assertEquals("one row for each stored row", 5, report.total)
        assertEquals(
            listOf("events" to 1, "dead_letters" to 1, "captures" to 1, "policy" to 1, "meta" to 1),
            report.tableCounts,
        )
        assertEquals(
            setOf("events", "dead_letters", "captures", "policy", "meta"),
            report.rows.map { it.table }.toSet(),
        )
    }

    @Test
    fun `an empty database is an empty audit, not a failure`() {
        val report = DiaryAudit.audit(DiaryAudit.Snapshot(), now = 0L)

        assertEquals(0, report.total)
        assertTrue(report.allIntact)
        assertEquals("0 events, 0 intact, 0 broken, the queue is empty", report.summary())
        assertNull(report.chainFirst)
    }

    // ------------------------------------------------------------------- 2. a tampered row

    @Test
    fun `a tampered payload is reported broken with its row id`() {
        val good = linked(seq = 1, id = "e1")
        val tampered =
            linked(seq = 2, id = "e2", previous = good.chainHash)
                .let { row -> row.copy(payload = row.payload.replace("hello", "edited")) }

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = listOf(good, tampered)), now = 0L)

        val broken = report.rows.filter { it.integrity == DiaryAudit.Integrity.BROKEN }
        assertEquals("exactly the edited row is broken", listOf("#2"), broken.map { it.rowId })
        assertEquals(
            "e2",
            broken
                .single()
                .columns
                .first { it.first == "event_id" }
                .second,
        )
        assertTrue(
            "the reason names the digest",
            broken.single().problems.any { it.contains("content digest does not match") },
        )
        assertEquals("the untouched row is still intact", DiaryAudit.Integrity.INTACT, report.rows.first().integrity)
    }

    /**
     * The case the chain exists for: an editor who changes the payload *and* the digest.
     *
     * A digest compared with itself proves nothing -- if the tampered row is the only source
     * of both numbers, they always agree. The chain is what makes the digest trustworthy,
     * because the next row's link was computed over the digest that was there before.
     */
    @Test
    fun `a payload edited together with its digest is caught by the chain`() {
        val first = linked(seq = 1, id = "e1")
        val second = linked(seq = 2, id = "e2", previous = first.chainHash)
        val payload = """{"package":"com.example.chat","text":"edited","observed_at":"2026-12-20T10:00:00Z"}"""
        val forged =
            second.copy(
                payload = payload,
                payloadSha256 = Sha256.hex(payload),
            )

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = listOf(first, forged)), now = 0L)

        assertEquals("the digest agrees with the payload, so only the chain can see it", listOf(2L), report.chainBreaks)
        assertEquals(DiaryAudit.Integrity.BROKEN, report.rows[1].integrity)
        assertTrue(report.rows[1].problems.any { it.contains("chain link") })
    }

    @Test
    fun `a row whose stored digest was edited is broken too`() {
        val row = queued(seq = 1, id = "e1").copy(payloadSha256 = "00".repeat(32))

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = listOf(row)), now = 0L)

        assertEquals(DiaryAudit.Integrity.BROKEN, report.rows.single().integrity)
        assertEquals(1, report.rows.count { it.integrity == DiaryAudit.Integrity.BROKEN })
    }

    @Test
    fun `a chain that was edited after the fact is reported at that row`() {
        val first = linked(seq = 1, id = "e1")
        val second = linked(seq = 2, id = "e2", previous = first.chainHash)
        // The second row renamed: its own link no longer recomputes from row 1's.
        val renamed = second.copy(eventId = "e2-renamed")

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = listOf(first, renamed)), now = 0L)

        assertEquals(listOf(2L), report.chainBreaks)
        assertEquals(DiaryAudit.Integrity.BROKEN, report.rows[1].integrity)
        assertTrue(report.rows[1].problems.any { it.contains("chain link") })
    }

    @Test
    fun `the chain is continuous for rows written in order`() {
        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = chainOf(5)), now = 0L)

        assertTrue("no break in a chain written by the store itself", report.chainBreaks.isEmpty())
        assertEquals(0, report.chainGaps)
        assertEquals("5 events, 5 intact, 0 broken, chain continuous from #1 to #5", report.summary())
    }

    /**
     * A queue drained from the front is not a broken chain.
     *
     * The queue deletes its oldest rows by design, so the first row of what is left has
     * nothing before it. It is reported as the start of the chain, and the rows after it stay
     * linked -- a removal at the front must not paint every later row as tampered.
     */
    @Test
    fun `a queue that drained from the front still links`() {
        val remaining = chainOf(4).drop(2)

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = remaining), now = 0L)

        assertEquals("the surviving rows are intact", 0, report.broken)
        assertTrue(report.chainBreaks.isEmpty())
        assertEquals("the first row left is the start of what is here", 3L, report.chainFirst)
    }

    @Test
    fun `a gap in the middle is reported as unchecked, not as tampered`() {
        val all = chainOf(4)

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = listOf(all[0], all[1], all[3])), now = 0L)

        assertEquals("a missing row is a gap", 1, report.chainGaps)
        assertEquals("and not an accusation", 0, report.broken)
        assertEquals(DiaryAudit.Integrity.UNCHECKED, report.rows.single { it.rowId == "#4" }.integrity)
    }

    /**
     * A row written before the chain existed is a row with no link, not a missing row.
     *
     * The v3 migration leaves `chain_hash` null on every row already on the phone, so the
     * first run after the upgrade sees exactly this shape. Calling it a gap would tell the
     * child a row was deleted when nothing was, and calling the rows after it broken would
     * accuse them of tampering: each is `unchecked`, and the summary says why.
     */
    @Test
    fun `a row with no link recorded is counted apart from a gap, and the rows after it are unchecked`() {
        val all = chainOf(3)
        val unlinked = all.map { row -> if (row.seq == 2L) row.copy(chainHash = null) else row }

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = unlinked), now = 0L)

        assertEquals("nothing was removed", 0, report.chainGaps)
        assertEquals("one row predates the chain", 1, report.chainUnlinked)
        assertEquals("nothing is accused", 0, report.broken)
        assertEquals(DiaryAudit.Integrity.UNCHECKED, report.rows.single { it.rowId == "#2" }.integrity)
        assertEquals(
            "the row after it cannot be checked either",
            DiaryAudit.Integrity.UNCHECKED,
            report.rows.single { it.rowId == "#3" }.integrity,
        )
        assertEquals(
            "3 events, 3 intact, 0 broken, chain unbroken, 1 row(s) with no link, from #1 to #3",
            report.summary(),
        )
    }

    // ---------------------------------------------------------------------- 3. signatures

    @Test
    fun `a policy's signature is verified against the pin, not the row's own key`() {
        val signer = keyPair()
        val other = keyPair()
        val row = signedPolicyRow(signer, body = """{"rules":{},"revision":3}""", revision = 3)
        val pins = mapOf("pinned-1" to pem(signer.public))

        val verified = DiaryAudit.audit(DiaryAudit.Snapshot(policies = listOf(row)), 0L, pinnedKeys = pins)

        assertEquals(DiaryAudit.Signature.VERIFIED, verified.rows.single().signature)
        assertEquals("the key is named by id", "pinned-1", verified.rows.single().keyId)

        // The same row against a pin for a different key: the signature is real, the key is not ours.
        val substituted =
            DiaryAudit.audit(
                DiaryAudit.Snapshot(policies = listOf(row)),
                0L,
                pinnedKeys = mapOf("pinned-1" to pem(other.public)),
            )
        assertEquals(DiaryAudit.Signature.NOT_VERIFIED, substituted.rows.single().signature)
        assertEquals(DiaryAudit.Integrity.BROKEN, substituted.rows.single().integrity)
    }

    @Test
    fun `an edited policy body makes the signature fail`() {
        val signer = keyPair()
        val row = signedPolicyRow(signer, body = """{"rules":{},"revision":3}""", revision = 3)
        val edited = row.copy(canonical = """{"rules":{},"revision":9}""", body = """{"rules":{},"revision":9}""")

        val report =
            DiaryAudit.audit(
                DiaryAudit.Snapshot(policies = listOf(edited)),
                0L,
                pinnedKeys = mapOf("pinned-1" to pem(signer.public)),
            )

        assertEquals(DiaryAudit.Signature.NOT_VERIFIED, report.rows.single().signature)
        assertEquals(DiaryAudit.Integrity.BROKEN, report.rows.single().integrity)
    }

    @Test
    fun `a policy stored before signatures were kept is not signed, not broken`() {
        val row = PolicyRow(revision = 2, keyId = "pinned-1", signingKeyPem = "pem", canonical = "{}", body = "{}", appliedAt = 1L)

        val report =
            DiaryAudit.audit(
                DiaryAudit.Snapshot(policies = listOf(row)),
                0L,
                pinnedKeys = mapOf("pinned-1" to pem(keyPair().public)),
            )

        assertEquals(DiaryAudit.Signature.NOT_SIGNED, report.rows.single().signature)
        assertEquals("nothing failed, so nothing is broken", DiaryAudit.Integrity.INTACT, report.rows.single().integrity)
    }

    @Test
    fun `a policy signed by a key this build does not carry is key unknown`() {
        val signer = keyPair()
        val row = signedPolicyRow(signer, body = """{"revision":1}""", revision = 1)

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(policies = listOf(row)), 0L, pinnedKeys = emptyMap())

        assertEquals(DiaryAudit.Signature.KEY_UNKNOWN, report.rows.single().signature)
        assertTrue("an unknown key is not a failed signature", report.allIntact)
    }

    @Test
    fun `an overflow receipt is verified against this phone's key`() {
        val device = keyPair()
        val eventId = "receipt-1"
        val observedAt = "2026-12-20T10:00:00Z"
        val signed = QueueOverflow.signedText(eventId, observedAt, 42L, evicted = 3, kept = 9)
        val signature = Base64.getEncoder().encodeToString(sign(device, signed))
        val payload =
            QueueOverflow.payload(
                eventId,
                observedAt,
                42L,
                evicted = 3,
                kept = 9,
                signatureBase64 = signature,
                keyFingerprint = "fingerprint",
            )
        val row = letter(seq = 1, id = eventId, payload = payload.toString())

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(deadLetters = listOf(row)), 0L, deviceKeyPem = pem(device.public))

        assertEquals(DiaryAudit.Signature.VERIFIED, report.rows.single().signature)

        // The same receipt under another phone's key is not verified -- the key is the caller's, not the payload's claim.
        val other = DiaryAudit.audit(DiaryAudit.Snapshot(deadLetters = listOf(row)), 0L, deviceKeyPem = pem(keyPair().public))
        assertEquals(DiaryAudit.Signature.NOT_VERIFIED, other.rows.single().signature)
    }

    @Test
    fun `a quarantine receipt is reported uncheckable rather than guessed at`() {
        val device = keyPair()
        val payload =
            QueueQuarantine.payload(
                eventId = "receipt-2",
                observedAt = "2026-12-20T10:00:00Z",
                localSeq = 43L,
                letters = listOf(QueueQuarantine.Letter("lost-1", "NOTIFICATION_POSTED", "", null, false)),
                kept = 8,
                signatureBase64 = Base64.getEncoder().encodeToString(ByteArray(64)),
                keyFingerprint = "fingerprint",
            )

        val report =
            DiaryAudit.audit(
                DiaryAudit.Snapshot(deadLetters = listOf(letter(seq = 1, id = "receipt-2", payload = payload.toString()))),
                0L,
                deviceKeyPem = pem(device.public),
            )

        assertEquals(DiaryAudit.Signature.UNCHECKABLE, report.rows.single().signature)
        assertFalse(
            "an uncheckable signature is not a failure",
            report.rows.single().signature == DiaryAudit.Signature.NOT_VERIFIED,
        )
    }

    // --------------------------------------------------------------- 4. complete details

    @Test
    fun `expanded details hold every payload key, unknown ones included`() {
        val payload = """{"package":"com.example.chat","text":"hi","future_field":{"nested":[1,2]},"another_new":"x"}"""
        val row = queued(seq = 1, id = "e1", payload = payload)

        val details = DiaryAudit.audit(DiaryAudit.Snapshot(events = listOf(row)), now = 0L).rows.single()

        val keys = details.payload.map { it.first }
        assertEquals("every key of the payload, sorted", listOf("another_new", "future_field", "package", "text"), keys)
        assertEquals(
            "a nested value is rendered whole rather than dropped",
            """{"nested":[1,2]}""",
            details.payload.first { it.first == "future_field" }.second,
        )
        assertEquals(listOf("another_new", "future_field"), details.unknownKeys)
        assertEquals("every column of the table is present", 8, details.columns.size)
    }

    @Test
    fun `a row with broken JSON still shows its whole raw payload`() {
        val row = queued(seq = 1, id = "e1", payload = """{"package":"x",""")

        val details = DiaryAudit.audit(DiaryAudit.Snapshot(events = listOf(row)), now = 0L).rows.single()

        assertEquals(DiaryAudit.Integrity.BROKEN, details.integrity)
        assertEquals(
            "the raw text is a column even when it cannot be parsed",
            """{"package":"x",""",
            details.columns.first { it.first == "payload" }.second,
        )
        assertTrue(details.payload.isEmpty())
    }

    @Test
    fun `a meta row shows its name and value and every policy column is present`() {
        val report =
            DiaryAudit.audit(
                DiaryAudit.Snapshot(
                    meta = listOf(MetaRow("event_local_seq", "7")),
                    policies = listOf(policyRow()),
                ),
                0L,
            )

        assertEquals(
            listOf("name", "value"),
            report.rows
                .first { it.table == "meta" }
                .columns
                .map { it.first },
        )
        assertEquals(
            listOf(
                "id",
                "revision",
                "key_id",
                "signing_key_pem",
                "canonical",
                "body",
                "applied_at",
                "signed_payload",
                "signature",
                "envelope_version",
            ),
            report.rows
                .first { it.table == "policy" }
                .columns
                .map { it.first },
        )
    }

    @Test
    fun `a policy's key is described by fingerprint and never printed`() {
        val key = keyPair()
        val report = DiaryAudit.audit(DiaryAudit.Snapshot(policies = listOf(policyRow(pem = pem(key.public)))), 0L)

        val shown =
            report.rows
                .single()
                .columns
                .first { it.first == "signing_key_pem" }
                .second
        assertTrue("a prefix of the PEM must not appear", !shown.contains("MCowBQYDK2Vw"))
        assertTrue(shown.startsWith("present, fingerprint "))
    }

    // ------------------------------------------------------------------------- 5. summary

    @Test
    fun `the summary counts the queue and says where the chain runs`() {
        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = chainOf(3)), now = 0L)

        assertEquals("3 events, 3 intact, 0 broken, chain continuous from #1 to #3", report.summary())
        assertTrue(report.allIntact)
        assertEquals(3, report.filtered(DiaryAudit.Filter.EVENTS).size)
        assertEquals(0, report.filtered(DiaryAudit.Filter.ATTENTION).size)
    }

    @Test
    fun `the filter for attention holds exactly the rows that failed`() {
        val good = linked(seq = 1, id = "e1")
        val bad = linked(seq = 2, id = "e2", previous = good.chainHash).copy(payloadSha256 = "00".repeat(32))

        val report = DiaryAudit.audit(DiaryAudit.Snapshot(events = listOf(good, bad)), now = 0L)

        assertEquals(listOf("#2"), report.filtered(DiaryAudit.Filter.ATTENTION).map { it.rowId })
    }

    // ------------------------------------------------------------------------- fixtures

    private fun queued(
        seq: Long,
        id: String,
        payload: String = """{"package":"com.example.chat","text":"hello","observed_at":"2026-12-20T10:00:00Z"}""",
    ): EventRow =
        EventRow(
            seq = seq,
            eventId = id,
            eventType = "NOTIFICATION_POSTED",
            notificationKey = "key-$id",
            contentHash = "collector-digest",
            payload = payload,
            payloadSha256 = Sha256.hex(payload),
        )

    /** A row with a correct link, given the one before it (or the start of the chain). */
    private fun linked(
        seq: Long,
        id: String,
        previous: String? = null,
    ): EventRow {
        val base = queued(seq, id)
        return base.copy(chainHash = ChainLink.next(previous, base))
    }

    /** [count] rows written the way the store writes them: each linked to the one before. */
    private fun chainOf(count: Int): List<EventRow> {
        var previous: String? = null
        return (1..count).map { seq ->
            val row = linked(seq.toLong(), "e$seq", previous)
            previous = row.chainHash
            row
        }
    }

    private fun letter(
        seq: Long,
        id: String,
        payload: String = """{"observed_at":"2026-12-20T10:00:00Z"}""",
    ): DeadLetterRow =
        DeadLetterRow(
            seq = seq,
            eventId = id,
            eventType = "NOTIFICATION_POSTED",
            observedAt = "2026-12-20T10:00:00Z",
            localSeq = null,
            quarantinedAt = 1L,
            security = 0,
            payload = payload,
            payloadSha256 = Sha256.hex(payload),
        )

    private fun policyRow(pem: String = "not a real key"): PolicyRow =
        PolicyRow(
            revision = 4,
            keyId = "pinned-1",
            signingKeyPem = pem,
            canonical = """{"revision":4}""",
            body = """{"revision":4}""",
            appliedAt = 1_000L,
        )

    /** A policy row carrying the envelope it was signed over, exactly as PolicyAcceptance stores it. */
    private fun signedPolicyRow(
        signer: KeyPair,
        body: String,
        revision: Int,
    ): PolicyRow {
        val envelope =
            PolicyEnvelope.Policy(
                deviceId = "device-1",
                familyId = "family-1",
                policyVersion = revision,
                bodySha256 = Sha256.hex(body),
                issuedAt = "2026-12-20T00:00:00.000Z",
                signingKeyId = "pinned-1",
            )
        val signed = (PolicyEnvelope.POLICY_DOMAIN + envelope.canonical()).toByteArray()
        return PolicyRow(
            revision = revision,
            keyId = "pinned-1",
            signingKeyPem = pem(signer.public),
            canonical = body,
            body = body,
            appliedAt = 1L,
            signedPayload = Base64.getEncoder().encodeToString(signed),
            signature = Base64.getEncoder().encodeToString(sign(signer, signed)),
            envelopeVersion = PolicyAcceptance.ENVELOPE_V2,
        )
    }

    private fun keyPair(): KeyPair = Ed25519.keyPairGenerator().generateKeyPair()

    private fun sign(
        keyPair: KeyPair,
        message: ByteArray,
    ): ByteArray =
        Ed25519.signature().run {
            initSign(keyPair.private)
            update(message)
            sign()
        }

    private fun pem(publicKey: PublicKey): String =
        "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getEncoder().encodeToString(publicKey.encoded) +
            "\n-----END PUBLIC KEY-----\n"
}
