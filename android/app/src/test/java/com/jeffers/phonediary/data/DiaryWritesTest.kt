package com.jeffers.phonediary.data

import android.content.Context
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.db.CaptureRow
import com.jeffers.phonediary.db.ChainLink
import com.jeffers.phonediary.db.DeadLetterRow
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.DiaryWrites
import com.jeffers.phonediary.db.EventRow
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import com.jeffers.phonediary.security.Sha256
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

/**
 * The writes that keep the diary checkable, against a real Room database.
 *
 * [DiaryAuditTest] proves the audit's arithmetic over rows it built itself. This proves the
 * other half: that the rows the store actually writes are the ones that arithmetic passes --
 * an appended row is linked, a rewritten one is re-linked with the tail behind it, a receipt
 * carries its digest -- and that the audit of this database finds nothing to report. Both
 * halves are needed: an audit that is right about rows nobody writes, or a writer the audit
 * would flag, are the same failure from either end.
 */
@RunWith(RobolectricTestRunner::class)
class DiaryWritesTest {
    @get:Rule
    val offMain = OffMainThreadRule()

    private lateinit var context: Context
    private lateinit var name: String
    private lateinit var database: PhoneDiaryDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        name = "diary-writes-${UUID.randomUUID()}.db"
        database = DiaryDatabase.open(context, name, FrameworkSQLiteOpenHelperFactory())
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(name)
    }

    private fun row(
        id: String,
        payload: String = """{"package":"com.example.chat","text":"hello","observed_at":"2026-12-20T10:00:00Z"}""",
    ): EventRow =
        EventRow(
            eventId = id,
            eventType = "NOTIFICATION_POSTED",
            notificationKey = "key-$id",
            contentHash = "collector-digest",
            payload = payload,
        )

    private fun audit(): DiaryAudit.Report = DiaryAudit.audit(DiaryAuditStore(database).snapshot(), now = 0L)

    @Test
    fun `the rows the store writes pass the audit`() {
        repeat(3) { index -> DiaryWrites.append(database, row("e$index")) }

        val report = audit()

        assertEquals("3 events, 3 intact, 0 broken, chain continuous from #1 to #3", report.summary())
        assertTrue(report.allIntact)
    }

    @Test
    fun `an appended row is linked to the one before it`() {
        val first = DiaryWrites.append(database, row("e1"))
        val second = DiaryWrites.append(database, row("e2"))

        assertEquals(ChainLink.next(null, first), first.chainHash)
        assertEquals(ChainLink.next(first.chainHash, second), second.chainHash)
        assertEquals(second.chainHash, database.audit().lastEventChain())
    }

    @Test
    fun `a rewritten row is re-linked and the tail behind it too`() {
        DiaryWrites.append(database, row("e1"))
        val second = DiaryWrites.append(database, row("e2"))
        DiaryWrites.append(database, row("e3"))

        DiaryWrites.replaceContent(
            database,
            second.seq,
            "NOTIFICATION_POSTED",
            "collector-digest",
            """{"package":"com.example.chat","text":"edited","observed_at":"2026-12-20T10:00:00Z"}""",
        )

        val report = audit()
        assertTrue("an ordinary in-place update is not a tamper", report.chainBreaks.isEmpty())
        assertEquals(0, report.broken)
        assertEquals(
            "the rewritten row's digest is of the new payload",
            Sha256.hex("""{"package":"com.example.chat","text":"edited","observed_at":"2026-12-20T10:00:00Z"}"""),
            report.rows.first { it.rowId == "#2" }.computedHash,
        )
    }

    @Test
    fun `a row edited behind the store's back is the one the audit reports`() {
        DiaryWrites.append(database, row("e1"))
        DiaryWrites.append(database, row("e2"))

        // Exactly what a rooted phone editing the encrypted file would do: change the text.
        database.openHelper.writableDatabase.execSQL(
            "UPDATE events SET payload = '{\"package\":\"com.example.chat\",\"text\":\"forged\"}' WHERE seq = 2",
        )

        val report = audit()
        assertEquals(listOf("#2"), report.rows.filter { it.integrity == DiaryAudit.Integrity.BROKEN }.map { it.rowId })
    }

    @Test
    fun `a deleted row is a gap the audit counts without accusing the rest`() {
        repeat(3) { index -> DiaryWrites.append(database, row("e$index")) }

        database.openHelper.writableDatabase.execSQL("DELETE FROM events WHERE seq = 2")

        val report = audit()
        assertEquals(1, report.chainGaps)
        assertEquals(0, report.broken)
    }

    @Test
    fun `a receipt line is written with its digest`() {
        DiaryWrites.recordCapture(database, CaptureRow(recordedAt = 1_000L, type = "NOTIFICATION_POSTED", label = "Messages"))

        val line = database.audit().captures().single()
        assertEquals(Sha256.hex("1000\u0000NOTIFICATION_POSTED\u0000Messages"), line.digest)
        assertEquals(DiaryAudit.Integrity.INTACT, audit().rows.single { it.table == "captures" }.integrity)
    }

    @Test
    fun `a dead letter is written with its payload digest`() {
        val payload = """{"observed_at":"2026-12-20T10:00:00Z"}"""
        DiaryWrites.shelveDeadLetter(
            database,
            DeadLetterRow(
                eventId = "d1",
                eventType = "NOTIFICATION_POSTED",
                observedAt = "2026-12-20T10:00:00Z",
                localSeq = null,
                quarantinedAt = 1L,
                security = 0,
                payload = payload,
            ),
        )

        assertEquals(
            Sha256.hex(payload),
            database
                .audit()
                .deadLetters()
                .single()
                .payloadSha256,
        )
    }
}
