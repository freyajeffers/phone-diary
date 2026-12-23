package com.jeffers.phonediary.security

import com.jeffers.phonediary.guard.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `dns_pause_15m` window: exactly fifteen minutes, on a clock nobody can move, kept on
 * disk so it survives the process that opened it.
 *
 * The pause is a promise with a deadline. It is opened from the block screen, which is then
 * dismissed, and the phone may sit in a pocket for the whole quarter of an hour — so the
 * deadline cannot be a timer in the process that granted it, and it cannot be the wall
 * clock, which a child can change. `elapsedRealtime` is monotonic inside one boot; the boot
 * it was measured on is stored beside it, because that clock restarts at every reboot.
 */
class DnsPauseWindowTest {
    private val prefs = FakeSharedPreferences()
    private val store = DnsPauseStore(prefs)
    private val boot = 41L
    private val start = 1_000_000L

    @Test
    fun `a pause is exactly fifteen minutes and then it is over`() {
        val window = DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot)
        assertEquals(15L * 60_000L, window.budgetMs)
        assertEquals(window.budgetMs, window.remaining(start, boot))
        assertEquals(1L, window.remaining(start + window.budgetMs - 1, boot))
        assertEquals(0L, window.remaining(start + window.budgetMs, boot))
        assertTrue(window.isOpen(start + window.budgetMs - 1, boot))
        assertFalse(window.isOpen(start + window.budgetMs, boot))
    }

    @Test
    fun `a window from another boot is over, whatever the clock says`() {
        // elapsedRealtime restarted, so the stored start measures a clock that no longer
        // exists. Reading it as "still running" would leave DNS open; reading it as "very
        // long" would leave it open for as long as the previous boot lasted.
        val window = DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot)
        assertEquals(0L, window.remaining(nowElapsedMs = 5L, nowBootCount = boot + 1))
        // An unreadable boot identity matches nothing, on purpose (BootCount.UNKNOWN).
        assertEquals(0L, window.remaining(nowElapsedMs = start, nowBootCount = BootCount.UNKNOWN))
        assertEquals(
            0L,
            DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, BootCount.UNKNOWN)
                .remaining(start, BootCount.UNKNOWN),
        )
    }

    @Test
    fun `a clock that went backwards cannot extend a window`() {
        val window = DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot)
        assertEquals(window.budgetMs, window.remaining(start - 60_000L, boot))
    }

    @Test
    fun `the window survives a process restart because it is on disk`() {
        assertTrue(store.save(DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot), start, boot))
        // A new instance over the same preferences: the process died, the record did not.
        val reopened = DnsPauseStore(prefs)
        assertEquals(DnsPauseWindow.BREAK_GLASS_MS - 5 * 60_000L, reopened.remaining(start + 5 * 60_000L, boot))
        assertNull(DnsPauseStore(FakeSharedPreferences()).load())
    }

    @Test
    fun `a second pause never shortens an open one and never exceeds the ceiling`() {
        store.save(DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot), start, boot)
        store.save(DnsPauseWindow(start + 60_000L, 60_000L, boot), start + 60_000L, boot)
        assertEquals(start + DnsPauseWindow.BREAK_GLASS_MS, store.load()?.deadlineElapsedMs)

        store.clear()
        store.save(DnsPauseWindow(start, 30L * 60_000L, boot), start, boot)
        assertEquals(
            "a caller cannot widen the code's own window",
            DnsPauseWindow.BREAK_GLASS_MS,
            store.load()?.budgetMs,
        )
    }

    @Test
    fun `an expired window is replaced instead of honoured`() {
        store.save(DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot), start, boot)
        val later = start + DnsPauseWindow.BREAK_GLASS_MS
        store.save(DnsPauseWindow(later, DnsPauseWindow.BREAK_GLASS_MS, boot), later, boot)
        assertEquals(later, store.load()?.startedElapsedMs)
    }

    @Test
    fun `clearing the window is what ends it`() {
        store.save(DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot), start, boot)
        store.clear()
        assertNull(store.load())
        assertEquals(0L, store.remaining(start + 1, boot))
    }

    @Test
    fun `an expired window is taken once, and an open one is never taken`() {
        store.save(DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot), start, boot)
        // Still open: the caller must not be told to resume, and the promise stays on disk.
        assertFalse(store.takeExpired(start + DnsPauseWindow.BREAK_GLASS_MS - 1, boot))
        assertTrue(store.load() != null)
        // At the deadline it is over: one caller takes it, a second finds nothing.
        assertTrue(store.takeExpired(start + DnsPauseWindow.BREAK_GLASS_MS, boot))
        assertNull(store.load())
        assertFalse(store.takeExpired(start + DnsPauseWindow.BREAK_GLASS_MS + 1, boot))
    }

    @Test
    fun `a window from another boot is taken, because there is nothing left to honour`() {
        store.save(DnsPauseWindow(start, DnsPauseWindow.BREAK_GLASS_MS, boot), start, boot)
        assertTrue(store.takeExpired(nowElapsedMs = 1L, nowBootCount = boot + 1))
        assertNull(store.load())
    }
}
