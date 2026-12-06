package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The setup screen's sentence. It used to be a static line — "Recording starts on the
 * next sync, within about fifteen minutes" — rendered from a local file, so a phone whose
 * family had been deleted kept promising to record. These cases pin the promise to what
 * the last sync actually did.
 */
class SyncProblemTest {
    private val now = 1_700_000_000_000L

    @Test
    fun `a device the server does not know separates sending, recording and enforcing`() {
        val text = SyncProblem.sentence(SyncProblem.DEVICE_UNKNOWN, "Winslow House", 0, now)
        assertTrue(text.contains("no longer registered with Winslow House"))
        // The screen this sentence appears on also lists today's saved activity and a
        // limit the phone is still applying. "Nothing is being recorded" therefore read
        // as a lie, so it must not appear at all.
        assertFalse(
            "the banner must not deny recording while the same page shows today's diary",
            text.contains("Nothing is being recorded"),
        )
        assertTrue("what stops is sending", text.contains("nothing new is being sent"))
        assertTrue("the local diary is kept", text.contains("recorded stays here"))
        // Enforcement belongs to the guard's own banner; this sentence must not promise
        // it, because the guard can be off while the phone is unregistered.
        assertFalse("no enforcement claim", text.contains("still apply"))
        assertTrue(SyncProblem.isBlocking(SyncProblem.DEVICE_UNKNOWN))
    }

    @Test
    fun `an expired sign-in is also blocking, and says so`() {
        val text = SyncProblem.sentence(SyncProblem.REAUTH_REQUIRED, "Winslow House", 0, now)
        assertTrue(text.contains("sign-in has expired"))
        assertTrue(SyncProblem.isBlocking(SyncProblem.REAUTH_REQUIRED))
    }

    @Test
    fun `a phone that has never synced gets a waiting sentence, not a promise of recording`() {
        val text = SyncProblem.sentence("", "Winslow House", 0, now)
        assertTrue(text.contains("Waiting for the first sync"))
        assertFalse("it must not claim recording already started", text.contains("Recording is running"))
    }

    @Test
    fun `a recent sync is reported in minutes`() {
        val text = SyncProblem.sentence("", "Winslow House", now - 10 * 60_000, now)
        assertTrue(text, text.contains("Last synced 10 minutes ago"))
        assertFalse(SyncProblem.isBlocking(""))
    }

    @Test
    fun `a stale sync is reported in hours, and named as a likely cause`() {
        val text = SyncProblem.sentence("", "Winslow House", now - 5 * 3_600_000, now)
        assertTrue(text, text.contains("has not synced for 5 hours"))
        assertTrue(text, text.contains("off or offline"))
    }

    @Test
    fun `a nameless family does not render an empty sentence`() {
        val text = SyncProblem.sentence(SyncProblem.DEVICE_UNKNOWN, "", 0, now)
        assertTrue(text, text.contains("your family"))
    }

    @Test
    fun `a clock that went backwards does not produce negative minutes`() {
        val text = SyncProblem.sentence("", "Winslow House", now + 60_000, now)
        assertTrue(text, text.contains("Synced just now"))
    }

    @Test
    fun `a healthy phone still says whose family it reports to`() {
        // The child is holding this phone. "Recording is running" without a name answers
        // a question nobody asked; the sentence has to say who can see it.
        for (millisAgo in listOf(0L, 10 * 60_000L, 5 * 3_600_000L)) {
            val text = SyncProblem.sentence("", "Winslow House", now - millisAgo, now)
            assertTrue(text, text.contains("Winslow House"))
        }
    }

    @Test
    fun `the waiting sentence names the family too`() {
        val text = SyncProblem.sentence("", "Winslow House", 0, now)
        assertTrue(text, text.contains("Winslow House"))
    }

    @Test
    fun `a nameless family reads as your family, never as an empty gap`() {
        val text = SyncProblem.sentence("", "", now - 10 * 60_000, now)
        assertTrue(text, text.contains("your family"))
    }

    /**
     * A freshly paired phone has no policy: policies are per device, so a family that
     * published for one phone has published nothing for the next. The screen used to
     * call that "Recording to …" — true of the sync and false of the recording, and the
     * parent watched an empty page believing the phone was sending.
     */
    @Test
    fun `a synced phone with no policy says it is set up but not recording`() {
        val problem = SyncProblem.effective("", lastSyncAtEpochMillis = now, policyRevision = 0)
        assertTrue(problem == SyncProblem.NO_POLICY)
        assertFalse("waiting for settings is not a failure", SyncProblem.isBlocking(problem))

        val text = SyncProblem.sentence(problem, "Winslow House", now, now)
        assertTrue(text.contains("Winslow House"))
        assertTrue("it must admit what is already flowing", text.contains("Only app usage totals"))
        assertFalse(
            "the family page shows usage totals from the moment the phone pairs, so this " +
                "sentence must not claim that nothing is recorded",
            text.contains("nothing is being recorded"),
        )
        assertTrue("and it must say where the setting lives", text.contains("parent's page"))
    }

    @Test
    fun `a phone that has never synced is still only waiting`() {
        assertTrue(SyncProblem.effective("", lastSyncAtEpochMillis = 0, policyRevision = 0).isEmpty())
    }

    @Test
    fun `a received policy returns the screen to its ordinary sentences`() {
        assertTrue(SyncProblem.effective("", lastSyncAtEpochMillis = now, policyRevision = 3).isEmpty())
    }

    @Test
    fun `a recorded problem outranks the missing policy`() {
        val problem =
            SyncProblem.effective(
                SyncProblem.DEVICE_UNKNOWN,
                lastSyncAtEpochMillis = now,
                policyRevision = 0,
            )
        assertTrue(problem == SyncProblem.DEVICE_UNKNOWN)
    }

    /**
     * The refusal is acknowledged to the server, so the parent's page can explain it. This
     * is the other half: the child's screen said nothing at all, and a policy the phone
     * refused every fifteen minutes looked exactly like a healthy phone.
     */
    @Test
    fun `a refused policy is reported without claiming the old rules are gone`() {
        val problem = SyncProblem.rejection("signature_invalid")

        assertEquals(SyncProblem.POLICY_REJECTED, SyncProblem.kind(problem))
        assertEquals("signature_invalid", SyncProblem.rejectionKind(problem))
        assertFalse("a refusal is not a blocking sync problem", SyncProblem.isBlocking(problem))

        val text = SyncProblem.sentence(problem, "Winslow House", now, now)
        assertTrue(text, text.contains("would not accept it"))
        assertTrue(text, text.contains("so it was not applied"))
        // The rules already stored still decide what the phone does. Saying otherwise
        // would let the next block screen read as a crash.
        assertTrue(text, text.contains("limits already on this phone still apply"))
        assertTrue(text, text.contains("Winslow House can see this on their page"))
        assertFalse("the child must not read the machine code", text.contains("signature_invalid"))
    }

    @Test
    fun `a changed signing key tells the family that pairing is the fix`() {
        val text = SyncProblem.sentence(SyncProblem.rejection("key_changed"), "Winslow House", now, now)
        assertTrue(text, text.contains("has to be paired again"))
        assertFalse(text, text.contains("key_changed"))
    }

    @Test
    fun `a hardening failure keeps its code but the child reads a sentence`() {
        val problem = SyncProblem.rejection("hardening_failed: private_dns_apply_failed")

        assertEquals("hardening_failed", SyncProblem.rejectionKind(problem))
        assertEquals(SyncProblem.POLICY_REJECTED, SyncProblem.kind(problem))
        val text = SyncProblem.sentence(problem, "Winslow House", now, now)
        assertTrue(text, text.contains("still apply"))
        assertFalse(text.contains("hardening_failed"))
        assertFalse(text.contains("private_dns_apply_failed"))
    }

    @Test
    fun `a rejection with no reason still reads as a sentence`() {
        val text = SyncProblem.sentence(SyncProblem.rejection(""), "", now, now)
        assertEquals(SyncProblem.POLICY_REJECTED, SyncProblem.kind(SyncProblem.rejection("")))
        assertTrue(text, text.contains("your family"))
        assertFalse(text.contains("POLICY_REJECTED"))
    }

    @Test
    fun `a stored rejection outranks the no-policy state`() {
        val stored = SyncProblem.rejection("hash_mismatch")
        assertEquals(stored, SyncProblem.effective(stored, lastSyncAtEpochMillis = now, policyRevision = 0))
    }
}
