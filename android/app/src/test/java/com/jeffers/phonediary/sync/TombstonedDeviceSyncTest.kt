package com.jeffers.phonediary.sync

import com.jeffers.phonediary.data.ApiError
import com.jeffers.phonediary.data.SyncAction
import com.jeffers.phonediary.data.SyncProblem
import com.jeffers.phonediary.data.syncAction
import com.jeffers.phonediary.data.syncProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A phone the family has folded away, as the sync side sees it.
 *
 * A merged or deleted device row is a tombstone: `current_device_id()` and
 * `pd_require_active_device()` refuse it, so every ingest RPC answers PT403 even
 * while the old account still holds a session. The phone must read that as a
 * standing refusal - surface it, stop, say "no longer registered" - and never as a
 * batch whose content is bad (which would bisect the queue and drop good events) or
 * as a transient failure worth retrying for ever.
 */
class TombstonedDeviceSyncTest {
    private fun refusal(code: String) = ApiError.fromCode(code)

    @Test
    fun `a tombstoned device's PT403 is a standing refusal, not a bad batch`() {
        val forbidden = refusal("PT403")

        assertEquals(SyncAction.SURFACE_TO_USER, forbidden.syncAction())
        assertEquals(SyncProblem.DEVICE_UNKNOWN, forbidden.syncProblem())
        // The distinction that matters: a content refusal starts the poison-pill
        // search and drops rows; this one must not.
        assertFalse(PoisonPill.isBatchRejection(forbidden))
        assertTrue(SyncProblem.isBlocking(SyncProblem.DEVICE_UNKNOWN))
    }

    @Test
    fun `the person holding the phone is told it is no longer registered, and what survives`() {
        val text = SyncProblem.sentence(SyncProblem.DEVICE_UNKNOWN, "Winslow House", 0, nowEpochMillis = 0L)

        assertTrue(text, text.contains("no longer registered with Winslow House"))
        assertTrue("the local diary is kept", text.contains("stays here"))
        assertTrue("and pairing again is the way back", text.contains("Pair it again"))
    }

    @Test
    fun `a family that deleted the row reads the same way as one that merged it`() {
        // Both tombstones answer PT403 from the ingest path, so the phone cannot and
        // must not guess which one happened.
        val merged = refusal("PT403")
        val deleted = refusal("PT403")

        assertEquals(merged.syncProblem(), deleted.syncProblem())
        assertEquals(merged.syncAction(), deleted.syncAction())
    }

    @Test
    fun `a tombstoned device is not mistaken for an expired sign-in`() {
        val forbidden = refusal("PT403")

        assertEquals(SyncProblem.DEVICE_UNKNOWN, forbidden.syncProblem())
        assertEquals(SyncAction.SURFACE_TO_USER, forbidden.syncAction())
        assertEquals(
            "an expired session has its own value",
            SyncProblem.REAUTH_REQUIRED,
            refusal("PT401").syncProblem(),
        )
        assertEquals(SyncAction.RE_AUTHENTICATE, refusal("PT401").syncAction())
    }
}
