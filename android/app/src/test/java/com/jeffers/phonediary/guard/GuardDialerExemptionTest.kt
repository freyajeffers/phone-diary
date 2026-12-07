package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.PauseScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T41: `scope: all` used to take the phone away on any handset whose dialer is not one of
 * the AOSP or Google names in [PauseScope.EMERGENCY_PACKAGES].
 *
 * The packages used here are the ones the test handsets actually report, not invented ones:
 * a Samsung SM-F741U answers `ACTION_DIAL` with `com.samsung.android.dialer` and draws the
 * in-call screen in `com.samsung.android.incallui`, while a Moto g stylus uses
 * `com.google.android.dialer` for both — which is why the defect was invisible on the Moto.
 */
class GuardDialerExemptionTest {
    private val exempt = setOf("com.jeffers.phonediary", "com.android.systemui", "com.android.launcher3")
    private val managed = setOf("com.android.chrome", "com.instagram.android")
    private val samsungDialers = setOf("com.samsung.android.dialer", "com.samsung.android.incallui")

    @Test
    fun `a resolved OEM dialer is not blocked by scope all`() {
        assertFalse(
            PauseScope.shouldBlock("com.samsung.android.dialer", PauseScope.ALL, managed, exempt, samsungDialers),
        )
    }

    @Test
    fun `the separately packaged in-call screen survives a pause`() {
        // Samsung keeps the in-call screen outside the dialer apk; blocking it would raise
        // the block screen on top of a call that is already connected.
        assertFalse(
            PauseScope.shouldBlock("com.samsung.android.incallui", PauseScope.ALL, managed, exempt, samsungDialers),
        )
    }

    @Test
    fun `a resolved dialer is not blocked even when a parent gave it a rule`() {
        // The emergency allowlist is checked before the scope: a limit on the Phone app must
        // not be able to turn a pause into a phone that cannot call.
        val withRule = managed + "com.samsung.android.dialer"
        assertFalse(
            PauseScope.shouldBlock("com.samsung.android.dialer", PauseScope.MANAGED, withRule, exempt, samsungDialers),
        )
    }

    @Test
    fun `the resolved set does not exempt an unrelated app`() {
        assertTrue(PauseScope.shouldBlock("com.android.chrome", PauseScope.ALL, managed, exempt, samsungDialers))
        assertTrue(PauseScope.shouldBlock("com.android.settings", PauseScope.ALL, managed, exempt, samsungDialers))
    }

    @Test
    fun `a blank entry in the resolved set never becomes a wildcard`() {
        assertTrue(
            PauseScope.shouldBlock("com.android.chrome", PauseScope.ALL, managed, exempt, setOf("", "   ")),
        )
    }

    @Test
    fun `the fallback list still holds an OEM dialer when resolution comes back empty`() {
        // Resolution needs package visibility and a TelecomManager that answers. If it comes
        // back empty the handset must still be able to call, so the fixed list carries the
        // only OEM spelling the project has field evidence for.
        assertFalse(
            PauseScope.shouldBlock("com.samsung.android.dialer", PauseScope.ALL, managed, exempt, emptySet()),
        )
        assertFalse(
            PauseScope.shouldBlock("com.samsung.android.incallui", PauseScope.ALL, managed, exempt, emptySet()),
        )
    }

    @Test
    fun `merge keeps the dialer, the dial handlers and the in-call screen`() {
        assertEquals(
            setOf("com.samsung.android.dialer", "com.samsung.android.incallui", "com.google.android.contacts"),
            DialerPackages.merge(
                telecomDialer = "com.samsung.android.dialer",
                dialHandlers = listOf("com.samsung.android.dialer", "com.google.android.contacts"),
                inCallUi = setOf("com.samsung.android.incallui"),
            ),
        )
    }

    @Test
    fun `merge ignores a null or blank dialer instead of exempting everything`() {
        assertEquals(
            setOf("com.android.dialer"),
            DialerPackages.merge(
                telecomDialer = null,
                dialHandlers = listOf("", " ", "com.android.dialer"),
                inCallUi = emptyList(),
            ),
        )
        assertEquals(emptySet<String>(), DialerPackages.merge(null, emptyList(), emptyList()))
    }

    @Test
    fun `an assistant that registers InCallService is not treated as a call screen`() {
        // Google's search app and Samsung's assistant both register an InCallService and are
        // launchable; exempting them would hand a child a permanent hole in `scope: all`.
        assertEquals(
            setOf("com.samsung.android.incallui"),
            DialerPackages.selectInCallUi(
                candidates =
                    setOf(
                        "com.samsung.android.incallui",
                        "com.google.android.googlequicksearchbox",
                        "com.samsung.android.bixby.agent",
                    ),
                systemPackages =
                    setOf(
                        "com.samsung.android.incallui",
                        "com.google.android.googlequicksearchbox",
                        "com.samsung.android.bixby.agent",
                    ),
                launchablePackages = setOf("com.google.android.googlequicksearchbox", "com.samsung.android.bixby.agent"),
            ),
        )
    }

    @Test
    fun `a user-installed app that registers InCallService is not exempt`() {
        // Only system packages are call screens. A sideloaded apk cannot make itself
        // unblockable by declaring the telecom service.
        assertEquals(
            emptySet<String>(),
            DialerPackages.selectInCallUi(
                candidates = setOf("com.example.selfmade.dialer"),
                systemPackages = emptySet(),
                launchablePackages = emptySet(),
            ),
        )
    }
}
