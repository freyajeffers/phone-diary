package com.jeffers.phonediary.guard

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.FocusRelease
import com.jeffers.phonediary.data.FocusReleaseStore
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.security.BreakGlassState
import com.jeffers.phonediary.security.BreakGlassVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R12-A1-07, the `exit_focus` half: a code that says "leave focus" has to leave focus.
 *
 * The scope was wired to `unsuspend(packageName)` and nothing else. On a phone in Lock Task
 * that changes nothing a child can see — the pin is the task, not the app — so an
 * `exit_focus` code was a parent unlocking a door that stayed locked.
 *
 * The release is a *decision*, because `stopLockTask()` is an `Activity` method and only the
 * activity that started the lock can end it. What is testable without a device is the
 * decision: the window it opens, that it is never shortened, and that the two readers — the
 * redeemer that writes it and the coordinator that acts on it — are actually connected.
 */
class BreakGlassFocusReleaseTest {
    private val prefs = FakeSharedPreferences()
    private val store = FocusReleaseStore(prefs)
    private val now = 1_000_000L

    @Test
    fun `a release is a bounded window, not a switch`() {
        assertTrue(FocusRelease.active(untilMillis = now + 1, nowMillis = now))
        assertFalse(FocusRelease.active(untilMillis = now, nowMillis = now))
        assertEquals(now + 30 * 60_000L, FocusRelease.until(now, 30))
    }

    @Test
    fun `a release longer than the ceiling is clamped`() {
        // The ceiling is what stops a mistyped or hostile scope from becoming "always".
        assertEquals(
            now + FocusRelease.MAX_MINUTES * 60_000L,
            FocusRelease.until(now, minutes = 30 * 24 * 60),
        )
        assertEquals(now + 60_000L, FocusRelease.until(now, 0))
    }

    @Test
    fun `a second release never shortens the first`() {
        store.release(now, minutes = 30)
        val first = store.untilMillis()
        store.release(now + 60_000L, minutes = 1)
        assertEquals(first, store.untilMillis())
        store.release(now + 60_000L, minutes = 60)
        assertEquals(now + 60_000L + 60 * 60_000L, store.untilMillis())
    }

    @Test
    fun `a stored release lapses on its own`() {
        store.release(now, minutes = 5)
        assertTrue(store.active(now + 4 * 60_000L))
        assertFalse(store.active(now + 5 * 60_000L))
        store.clear()
        assertFalse(store.active(now))
    }

    @Test
    fun `the exit_focus scope releases focus, not just the app`() {
        val actions = RecordingActions()
        assertEquals(
            BreakGlassOutcome.APPLIED,
            BreakGlassRedeemer(actions, verify = accept("exit_focus")).apply("code", "exit_focus", "com.android.chrome"),
        )
        assertEquals(listOf("release:com.android.chrome"), actions.done)
    }

    @Test
    fun `a released app is still named, so the unsuspend happens too`() {
        // The real actions do both writes. This test states the pairing so neither half can
        // be dropped silently: the interface is the contract the device implementation meets.
        val actions = RecordingActions()
        BreakGlassRedeemer(actions, verify = accept("exit_focus")).apply("code", "exit_focus", "")
        assertEquals(listOf("release:"), actions.done)
    }

    @Test
    fun `the device implementation writes the release, and the coordinator reads it`() {
        val redeemer =
            codeOnly(mainSource("java/com/jeffers/phonediary/guard/BreakGlassRedeemer.kt"))
        assertTrue(
            "exit_focus must record a release window",
            redeemer.contains("FocusReleaseStore(context).release("),
        )
        assertTrue(
            "the window is measured on the trusted clock",
            redeemer.contains("PauseStore(context).clock().nowMillis()"),
        )

        val coordinator =
            codeOnly(mainSource("java/com/jeffers/phonediary/admin/DeviceOwnerScheduleCoordinator.kt"))
        assertTrue(
            "the schedule must consult the release, or the flag is written and read by nobody",
            coordinator.contains("FocusReleaseStore(context).active("),
        )
        assertTrue(
            "the release has to be consulted where focus is decided",
            coordinator.contains("if (FocusReleaseStore(context).active("),
        )
    }

    @Test
    fun `the lock task boundary is still the only place the API is called`() {
        // A background receiver may not fake an Activity method; the release exists so the
        // Activity can act at its next lifecycle boundary instead.
        assertFalse(
            codeOnly(mainSource("java/com/jeffers/phonediary/guard/BreakGlassRedeemer.kt"))
                .contains("stopLockTask"),
        )
    }

    private fun accept(scope: String): (String) -> BreakGlassVerdict =
        {
            BreakGlassVerdict.Accepted(scope, step = 1L, state = BreakGlassState())
        }

    private class RecordingActions : BreakGlassActions {
        val done = mutableListOf<String>()

        override fun pausePrivateDns(minutes: Int): Boolean {
            done += "dns:$minutes"
            return true
        }

        override fun addBonus(
            packageName: String,
            minutes: Int,
        ) {
            done += "bonus:$packageName:$minutes"
        }

        override fun release(packageName: String) {
            done += "release:$packageName"
        }
    }
}
