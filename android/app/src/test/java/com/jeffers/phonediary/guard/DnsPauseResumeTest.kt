package com.jeffers.phonediary.guard

import com.jeffers.phonediary.security.DnsPauseStore
import com.jeffers.phonediary.security.DnsPauseWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A pause ends on its own deadline, and somebody is there to see it end.
 *
 * The window is on disk, so the deadline survives the process; what does not survive is a
 * callback. The "did it end while nobody was looking" question is asked at process start and
 * by the DNS restore worker, and it must do nothing at all while the window is still open.
 */
class DnsPauseResumeTest {
    private val prefs = FakeSharedPreferences()
    private val store = DnsPauseStore(prefs)
    private val boot = 7L
    private val start = 500_000L
    private val window = DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot)
    private var resumes = 0
    private val resume: () -> Boolean = {
        resumes++
        true
    }

    @Test
    fun `an open window has time left and is not resumed`() {
        store.save(window, start, boot)
        assertTrue(window.isOpen(start + 1, boot))
        assertEquals(window.budgetMs - 1, store.remaining(start + 1, boot))
        assertFalse(resumeExpiredIfDue(store, start + 1, boot, resume))
        assertEquals(0, resumes)
        assertTrue("an open promise stays on disk", store.load() != null)
    }

    @Test
    fun `an expired window resumes exactly once`() {
        store.save(window, start, boot)
        assertTrue(resumeExpiredIfDue(store, start + window.budgetMs, boot, resume))
        assertEquals(1, resumes)
        assertNull(store.load())
        // The worker and the process start both ask; only the first one acts.
        assertFalse(resumeExpiredIfDue(store, start + window.budgetMs + 1, boot, resume))
        assertEquals(1, resumes)
    }

    @Test
    fun `a window from another boot has nothing left to honour`() {
        // Same answer as an expired one: elapsedRealtime restarted, so the locked host is
        // the only safe state and the record is worth nothing.
        store.save(window, start, boot)
        assertTrue(resumeExpiredIfDue(store, start + 1, boot + 1, resume))
        assertEquals(1, resumes)
        assertNull(store.load())
    }

    @Test
    fun `the record is what makes the end reachable, so it is cleared and not rewritten`() {
        store.save(window, start, boot)
        store.clear()
        assertNull(store.load())
        assertFalse(resumeExpiredIfDue(store, start + window.budgetMs, boot, resume))
        assertEquals(0, resumes)
    }

    @Test
    fun `a pause that ends early takes its record with it`() {
        // The network validated before the code's window ran out, so the callback restored
        // the host. The record must go too: left behind, its later expiry would restore the
        // locked host in the middle of an unrelated captive-portal window.
        store.save(window, start, boot)
        assertTrue(endBreakGlassPauseEarly(store, start + 1, boot))
        assertNull(store.load())
        // A subsequent window (a captive portal's) is then the only thing that can end.
        assertFalse(resumeExpiredIfDue(store, start + 2, boot, resume))
        assertEquals(0, resumes)
    }

    @Test
    fun `a window at its deadline is cleared here too, and the host is restored once`() {
        // remaining() is zero at the deadline, so the window is not "open" and this path
        // clears it like the deadline path would; whatever runs next finds nothing left.
        store.save(window, start, boot)
        assertFalse(endBreakGlassPauseEarly(store, start + window.budgetMs, boot))
        assertNull(store.load())
        assertFalse(resumeExpiredIfDue(store, start + window.budgetMs, boot, resume))
        assertEquals(0, resumes)
    }
}
