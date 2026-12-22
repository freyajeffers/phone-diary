package com.jeffers.phonediary.data

import com.jeffers.phonediary.data.QueueQuarantine.Health
import com.jeffers.phonediary.data.QueueQuarantine.Letter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules that decide when the queue reads as `QUEUE_QUARANTINED` and when it recovers.
 *
 * They are a value on purpose. The alternative is an `if` chain inside a worker, where the
 * only way to test "an inconclusive pass does not clear the state" is to run a server; here
 * every transition is a function of the previous state and one fact.
 */
class QueueQuarantineTransitionTest {
    private fun letter(
        id: String,
        type: String = "NOTIFICATION_POSTED",
    ) = Letter(eventId = id, eventType = type, observedAt = "2026-12-22T00:00:00Z", localSeq = 1, security = false)

    @Test
    fun `a fresh queue is healthy and carries no streak`() {
        val health = Health()

        assertEquals(QueueQuarantine.HEALTHY, health.state)
        assertFalse(health.quarantined)
        assertEquals(0, health.streak)
    }

    @Test
    fun `setting a row aside enters the state and counts the pass`() {
        val next = QueueQuarantine.afterQuarantine(Health(), removed = 1, now = 500L, receiptId = "r1")

        assertEquals(QueueQuarantine.QUARANTINED, next.state)
        assertTrue(next.quarantined)
        assertEquals(1, next.streak)
        assertEquals(500L, next.lastQuarantinedAt)
        assertEquals("r1", next.lastReceipt)
    }

    @Test
    fun `a second refusing pass adds to the streak instead of restarting it`() {
        val once = QueueQuarantine.afterQuarantine(Health(), 1, 500L, "r1")
        val twice = QueueQuarantine.afterQuarantine(once, 2, 900L, "r2")

        assertEquals(2, twice.streak)
        assertEquals("r2", twice.lastReceipt)
    }

    @Test
    fun `a pass that removed nothing changes nothing`() {
        // The re-isolation of rows already on the shelf: a crash-recovery re-run must not
        // read as a second quarantine.
        val once = QueueQuarantine.afterQuarantine(Health(), 1, 500L, "r1")

        assertEquals(once, QueueQuarantine.afterQuarantine(once, 0, 900L, "r2"))
    }

    @Test
    fun `a receipt-less pass keeps the receipt it already had`() {
        val once = QueueQuarantine.afterQuarantine(Health(), 1, 500L, "r1")
        val receiptOnly = QueueQuarantine.afterQuarantine(once, 1, 900L, receiptId = null)

        assertEquals("a receipt-only pass must not erase the pointer", "r1", receiptOnly.lastReceipt)
        assertEquals(2, receiptOnly.streak)
    }

    @Test
    fun `a settled batch leaves the state and resets the streak`() {
        val stuck = QueueQuarantine.afterQuarantine(Health(), 1, 500L, "r1")

        val recovered = QueueQuarantine.afterSettled(stuck)

        assertEquals(QueueQuarantine.HEALTHY, recovered.state)
        assertFalse(recovered.quarantined)
        assertEquals(0, recovered.streak)
        // Recovery ends the state, not the evidence.
        assertEquals(500L, recovered.lastQuarantinedAt)
    }

    @Test
    fun `settling a healthy queue is a no-op`() {
        assertEquals(Health(), QueueQuarantine.afterSettled(Health()))
    }

    @Test
    fun `an ordinary pass is summarised and a receipt-only pass is not`() {
        assertTrue(QueueQuarantine.summarises(listOf(letter("e1"))))
        assertTrue(
            "a mixed pass names every row, receipt included",
            QueueQuarantine.summarises(listOf(letter("r"), letter("e1"))),
        )
        // The loop this prevents: a refused receipt that quarantines itself by writing
        // another receipt.
        assertFalse(QueueQuarantine.summarises(listOf(letter("r", QueueQuarantine.EVENT_TYPE))))
    }
}
