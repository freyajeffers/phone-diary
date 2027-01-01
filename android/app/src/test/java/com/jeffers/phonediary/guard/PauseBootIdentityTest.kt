package com.jeffers.phonediary.guard

import com.jeffers.phonediary.security.BootIdentity
import com.jeffers.phonediary.security.TrustedClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R12-CR-09: which boot a pause deadline belongs to.
 *
 * The pause is decided on the monotonic clock while the phone stays on the boot it began in, and on
 * the wall deadline after a restart, so the boot identity is the switch that decides how long a
 * parent's pause lasts. The count now comes from [com.jeffers.phonediary.security.BootCount], which
 * persists it and moves it once per boot; this pins that the store files a pause under whatever
 * identity it is given, and follows it when it changes.
 */
class PauseBootIdentityTest {
    private val prefs = FakeSharedPreferences()

    private fun store(counting: Long): PauseStore = PauseStore(prefs, bootIdentity = { BootIdentity(counting, 0L, counting) })

    @Test
    fun `a pause is filed under the boot that started it`() {
        store(counting = 5L).pauseUntil(epochMillis = 9_000L, nowWallMillis = 1_000L)

        assertEquals(5L, prefs.getLong("paused_boot", -1L))
        assertEquals(9_000L, prefs.getLong("paused_until", 0L))
        // Eight seconds of monotonic time from now, not the wall difference: elapsed 0 here.
        assertEquals(8_000L, prefs.getLong("paused_until_elapsed", -1L))
    }

    @Test
    fun `a pause from an earlier boot is decided by its wall deadline, not this boot's elapsed clock`() {
        // A pause far in the future, so the wall deadline is active on any real clock.
        val until = System.currentTimeMillis() + 3_600_000L
        store(counting = 5L).pauseUntil(epochMillis = until)

        // Same boot: the elapsed deadline decides, and it is active.
        assertEquals(until, store(counting = 5L).activeDeadline()?.untilWall)

        // A reboot: elapsedRealtime restarted, so the stored elapsed deadline is a number about a
        // clock that no longer exists and only the wall instant may decide.
        val afterReboot = store(counting = 6L).activeDeadline()
        assertEquals(until, afterReboot?.untilWall)
        assertNull(
            "a past wall deadline ends it on the new boot",
            PauseStore(prefs, bootIdentity = { BootIdentity(6L, 0L, 6L) })
                .also { it.pauseUntil(epochMillis = 1L) }
                .activeDeadline(),
        )
    }

    @Test
    fun `the trusted clock reports no anchor until a trusted source speaks`() {
        val clock = store(counting = 5L).clock()

        // The enrolment anchor is this phone's own reading paired with its own wall clock: the
        // numbers agree perfectly, and that agreement is not evidence that either was right.
        assertEquals(TrustedClock.Trust.NO_ANCHOR, clock.trust())
        assertNull("no caller gets a trusted instant from it", clock.trustedNowMillis())
    }
}
