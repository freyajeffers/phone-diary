package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R12-CR-09: which boot a pause deadline belongs to.
 *
 * The pause is decided on the monotonic clock while the phone stays on the boot it began in,
 * and on the wall deadline after a restart, so the boot identity is the switch that decides
 * how long a parent's pause lasts. It used to be inferred from `elapsedRealtime` going
 * backwards — which is a reboot the phone can miss when the reading is taken inside the first
 * seconds after the restart. The platform's own `BOOT_COUNT` names the boot, so both signals
 * are consulted now.
 */
class PauseBootIdentityTest {
    private val prefs = FakeSharedPreferences()

    private fun store(counting: Long) = PauseStore(prefs, bootCount = { counting })

    /** A phone that has been read once on boot 1, with no reboot to infer. */
    private fun seenOnceOnBootOne() {
        prefs
            .edit()
            .putLong("last_elapsed", 0L)
            .putLong("boot", 1L)
            .putLong("boot_count", 5L)
            .apply()
    }

    @Test
    fun `a changed boot count is a new boot even when elapsed time did not go backwards`() {
        seenOnceOnBootOne()
        // elapsedRealtime reads 0 in a JVM test, so the backwards inference cannot fire and
        // the count is the only signal that can move the boot.
        store(counting = 6L).clock()
        assertEquals(2L, prefs.getLong("boot", -1L))
    }

    @Test
    fun `the same boot count does not advance the boot on every read`() {
        seenOnceOnBootOne()
        store(counting = 5L).clock()
        store(counting = 5L).clock()
        assertEquals(1L, prefs.getLong("boot", -1L))
    }

    @Test
    fun `an unreadable boot count never invents a reboot`() {
        seenOnceOnBootOne()
        store(counting = -1L).clock()
        assertEquals(1L, prefs.getLong("boot", -1L))
        assertEquals(-1L, prefs.getLong("boot_count", Long.MIN_VALUE))
    }

    @Test
    fun `a first read on a fresh phone records the count without advancing`() {
        store(counting = 3L).clock()
        assertEquals(1L, prefs.getLong("boot", -1L))
        assertEquals(3L, prefs.getLong("boot_count", -1L))
    }
}
