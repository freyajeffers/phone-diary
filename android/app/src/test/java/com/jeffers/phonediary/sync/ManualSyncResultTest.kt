package com.jeffers.phonediary.sync

import com.jeffers.phonediary.data.SyncProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The receipt for an explicit check-in.
 *
 * The one thing this must never do is call a refused or delayed pass a success: a phone
 * whose family was deleted used to keep saying "this phone is set up" for the same reason —
 * nobody checked what the pass actually recorded.
 */
class ManualSyncResultTest {
    @Test
    fun `a completed pass with no problem is a check-in`() {
        assertEquals(ManualSyncResult.CHECKED_IN, ManualSyncResult.of(completed = true, problem = ""))
    }

    @Test
    fun `a completed pass on a phone with no policy yet still checked in`() {
        assertEquals(
            ManualSyncResult.CHECKED_IN,
            ManualSyncResult.of(completed = true, problem = SyncProblem.NO_POLICY),
        )
    }

    @Test
    fun `a retry is not reported as a check-in`() {
        assertEquals(ManualSyncResult.TRY_AGAIN, ManualSyncResult.of(completed = false, problem = ""))
    }

    @Test
    fun `an unknown device wins over the pass reporting success`() {
        // The device-unknown path marks the problem and returns success, because retrying a
        // row the server does not have is pointless. From the button's point of view that is
        // still a refusal, and it has to read like one.
        assertEquals(
            ManualSyncResult.REFUSED,
            ManualSyncResult.of(completed = true, problem = SyncProblem.DEVICE_UNKNOWN),
        )
    }

    @Test
    fun `an expired sign-in is a refusal`() {
        assertEquals(
            ManualSyncResult.REFUSED,
            ManualSyncResult.of(completed = false, problem = SyncProblem.REAUTH_REQUIRED),
        )
    }

    @Test
    fun `the refusal sentence says the phone has to be paired`() {
        val sentence = ManualSyncResult.REFUSED.sentence()
        assertTrue(sentence, sentence.contains("paired again"))
        assertFalse("a refusal must not read as success", sentence.contains("Checked in"))
    }

    @Test
    fun `the retry sentence does not claim the phone stopped`() {
        val sentence = ManualSyncResult.TRY_AGAIN.sentence()
        assertTrue(sentence, sentence.contains("keeps trying"))
        assertFalse(sentence, sentence.contains("Checked in"))
    }

    @Test
    fun `every outcome says something`() {
        ManualSyncResult.entries.forEach { result ->
            assertTrue(result.name, result.sentence().isNotBlank())
        }
    }
}
