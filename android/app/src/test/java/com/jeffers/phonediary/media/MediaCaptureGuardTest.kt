package com.jeffers.phonediary.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate between a parent's ask and a camera.
 *
 * Every assertion here is a way a capture must not happen, plus the one way it may. The phone's
 * service is allowed to be boring; this is where the dangerous decisions are proven without a
 * device, and W11-03's bench is left to measure the hardware.
 */
class MediaCaptureGuardTest {
    private val now = 1_000_000L

    private fun request(
        kind: MediaCaptureGuard.Kind = MediaCaptureGuard.Kind.PHOTO,
        expiresInMillis: Long = MediaCaptureGuard.REQUEST_TTL_MILLIS,
    ) = MediaCaptureGuard.Request(
        id = "r1",
        kind = kind,
        requestedAtMillis = now,
        expiresAtMillis = now + expiresInMillis,
        nonce = "nonce-1",
    )

    private fun decide(
        asked: MediaCaptureGuard.Request? = request(),
        at: Long = now,
        killSwitch: Boolean = false,
        consented: Boolean = true,
        projection: Boolean = false,
    ) = MediaCaptureGuard.decide(asked, at, killSwitch, consented, projection)

    @Test
    fun `a live request with consent is allowed`() {
        assertEquals(MediaCaptureGuard.Decision.Allow, decide())
    }

    @Test
    fun `the kill switch wins over everything, including a valid request`() {
        assertEquals(
            MediaCaptureGuard.Decision.Refuse(MediaCaptureGuard.Refusal.KILL_SWITCH_ON),
            decide(killSwitch = true),
        )
    }

    @Test
    fun `a request that lapsed while the phone slept is refused at its own deadline`() {
        assertEquals(
            MediaCaptureGuard.Decision.Refuse(MediaCaptureGuard.Refusal.REQUEST_EXPIRED),
            decide(at = now + MediaCaptureGuard.REQUEST_TTL_MILLIS),
        )
        assertEquals(
            MediaCaptureGuard.Decision.Allow,
            decide(at = now + MediaCaptureGuard.REQUEST_TTL_MILLIS - 1),
        )
    }

    @Test
    fun `a request without an identity or a nonce is malformed`() {
        assertEquals(
            MediaCaptureGuard.Decision.Refuse(MediaCaptureGuard.Refusal.REQUEST_MALFORMED),
            decide(asked = null),
        )
        assertEquals(
            MediaCaptureGuard.Decision.Refuse(MediaCaptureGuard.Refusal.REQUEST_MALFORMED),
            decide(asked = request().copy(nonce = "")),
        )
    }

    @Test
    fun `collection consent is required even for a screenshot`() {
        assertEquals(
            MediaCaptureGuard.Decision.Refuse(MediaCaptureGuard.Refusal.CONSENT_WITHDRAWN),
            decide(consented = false),
        )
    }

    @Test
    fun `a screenshot needs the screen-capture consent, a photo does not`() {
        assertEquals(
            MediaCaptureGuard.Decision.Refuse(MediaCaptureGuard.Refusal.MEDIA_PROJECTION_MISSING),
            decide(asked = request(MediaCaptureGuard.Kind.SCREENSHOT), projection = false),
        )
        assertEquals(
            MediaCaptureGuard.Decision.Allow,
            decide(asked = request(MediaCaptureGuard.Kind.SCREENSHOT), projection = true),
        )
        assertEquals(MediaCaptureGuard.Decision.Allow, decide(asked = request(MediaCaptureGuard.Kind.PHOTO)))
    }

    @Test
    fun `the wire vocabulary is closed`() {
        assertEquals(MediaCaptureGuard.Kind.PHOTO, MediaCaptureGuard.kindFromWire("photo"))
        assertEquals(MediaCaptureGuard.Kind.SCREENSHOT, MediaCaptureGuard.kindFromWire(" Screenshot "))
        assertEquals(MediaCaptureGuard.Kind.AUDIO, MediaCaptureGuard.kindFromWire("audio"))
        assertEquals(MediaCaptureGuard.Kind.VIDEO, MediaCaptureGuard.kindFromWire("video"))
        assertNull(MediaCaptureGuard.kindFromWire("selfie"))
        assertNull(MediaCaptureGuard.kindFromWire(null))
    }

    @Test
    fun `the hard cutoff is thirty seconds, inclusive`() {
        assertEquals(now + MediaCaptureGuard.MAX_CAPTURE_MILLIS, MediaCaptureGuard.deadlineMillis(now))
        assertFalse(MediaCaptureGuard.shouldStop(MediaCaptureGuard.MAX_CAPTURE_MILLIS - 1))
        assertTrue(MediaCaptureGuard.shouldStop(MediaCaptureGuard.MAX_CAPTURE_MILLIS))
        assertTrue(MediaCaptureGuard.shouldStop(MediaCaptureGuard.MAX_CAPTURE_MILLIS + 1))
    }

    @Test
    fun `a kill switch stops the capture inside half a second`() {
        assertTrue(MediaCaptureGuard.abortedWithinBudget(switchAtMillis = 10, stoppedAtMillis = 10))
        assertTrue(MediaCaptureGuard.abortedWithinBudget(switchAtMillis = 10, stoppedAtMillis = 510))
        assertFalse(MediaCaptureGuard.abortedWithinBudget(switchAtMillis = 10, stoppedAtMillis = 511))
        // An abort recorded before the switch is not an abort caused by it.
        assertFalse(MediaCaptureGuard.abortedWithinBudget(switchAtMillis = 10, stoppedAtMillis = 9))
    }

    @Test
    fun `a receipt is a duration the phone can defend`() {
        val receipt =
            MediaCaptureGuard.receiptFor(
                request = request(),
                startedAtMillis = now,
                stoppedAtMillis = now + 12_500,
                byteSize = 2048,
                sha256 = "a".repeat(64),
            )
        assertEquals(12.5, receipt!!.durationSeconds, 0.0)
        assertEquals("r1", receipt.requestId)
        assertEquals(MediaCaptureGuard.Kind.PHOTO, receipt.kind)
    }

    @Test
    fun `a capture longer than thirty seconds is refused, never shortened`() {
        assertNull(
            MediaCaptureGuard.receiptFor(
                request = request(),
                startedAtMillis = now,
                stoppedAtMillis = now + MediaCaptureGuard.MAX_CAPTURE_MILLIS + 1,
                byteSize = 2048,
                sha256 = "a".repeat(64),
            ),
        )
    }

    @Test
    fun `a receipt with no bytes or a malformed digest is not sent`() {
        assertNull(MediaCaptureGuard.receiptFor(request(), now, now + 1_000, 0, "a".repeat(64)))
        assertNull(MediaCaptureGuard.receiptFor(request(), now, now + 1_000, 1, "not-a-hash"))
        assertNull(MediaCaptureGuard.receiptFor(request(), now, now + 1_000, 1, "A".repeat(64)))
        assertNull(MediaCaptureGuard.receiptFor(null, now, now + 1_000, 1, "a".repeat(64)))
        assertNull(MediaCaptureGuard.receiptFor(request(), now, now, 1, "a".repeat(64)))
    }

    @Test
    fun `the last legal capture is reported as exactly thirty seconds`() {
        val receipt =
            MediaCaptureGuard.receiptFor(
                request = request(),
                startedAtMillis = now,
                stoppedAtMillis = now + MediaCaptureGuard.MAX_CAPTURE_MILLIS,
                byteSize = 1,
                sha256 = "b".repeat(64),
            )
        assertEquals(30.0, receipt!!.durationSeconds, 0.0)
    }
}
