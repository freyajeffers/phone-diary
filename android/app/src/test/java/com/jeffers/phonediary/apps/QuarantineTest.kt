package com.jeffers.phonediary.apps

import com.jeffers.phonediary.data.ManagedDevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The quarantine matrix, without a phone.
 *
 * The expensive mistakes are both directions: suspending a keyboard or the launcher breaks
 * the device that is meant to be protected, and failing to suspend a game leaves the
 * loophole open. Every rule therefore has a case that fires and a case that must not.
 */
class QuarantineTest {
    private val self = "com.jeffers.phonediary"

    private fun decide(
        packageName: String = "com.example.game",
        isSystem: Boolean = false,
        isLaunchable: Boolean = true,
        isHome: Boolean = false,
        isInputMethod: Boolean = false,
        isDialer: Boolean = false,
        policy: ManagedDevicePolicy = ManagedDevicePolicy(),
        hasBudgetRule: Boolean = false,
    ) = Quarantine.decide(
        packageName = packageName,
        selfPackage = self,
        isSystem = isSystem,
        isLaunchable = isLaunchable,
        isHome = isHome,
        isInputMethod = isInputMethod,
        isDialer = isDialer,
        policy = policy,
        hasBudgetRule = hasBudgetRule,
    )

    @Test
    fun `an ordinary new app waits for a parent`() {
        val decision = decide()
        assertEquals(Quarantine.Verdict.WAIT, decision.verdict)
        assertTrue(decision.quarantine)
    }

    @Test
    fun `an approved app is not quarantined`() {
        val policy =
            ManagedDevicePolicy(
                quarantine = ManagedDevicePolicy.QuarantinePolicy(approved = setOf("com.example.game")),
            )
        val decision = decide(policy = policy)
        assertEquals(Quarantine.Verdict.APPROVED, decision.verdict)
        assertFalse(decision.quarantine)
    }

    @Test
    fun `naming the app in the limits is approval too`() {
        val decision = decide(hasBudgetRule = true)
        assertEquals(Quarantine.Verdict.APPROVED, decision.verdict)
        assertFalse(decision.quarantine)
    }

    @Test
    fun `a family that turned quarantine off keeps a new app usable`() {
        val policy =
            ManagedDevicePolicy(
                quarantine = ManagedDevicePolicy.QuarantinePolicy(enabled = false),
            )
        assertFalse(decide(policy = policy).quarantine)
    }

    @Test
    fun `the roles the phone needs are never suspended`() {
        assertFalse(decide(packageName = self).quarantine)
        assertEquals(Quarantine.Verdict.SELF, decide(packageName = self).verdict)

        val home = decide(isHome = true)
        assertEquals(Quarantine.Verdict.HOME, home.verdict)
        assertFalse(home.quarantine)

        val keyboard = decide(isInputMethod = true)
        assertEquals(Quarantine.Verdict.INPUT_METHOD, keyboard.verdict)
        assertFalse(keyboard.quarantine)

        val dialer = decide(isDialer = true)
        assertEquals(Quarantine.Verdict.DIALER, dialer.verdict)
        assertFalse(dialer.quarantine)
    }

    @Test
    fun `system packages and things nobody can open are left alone`() {
        val system = decide(isSystem = true)
        assertEquals(Quarantine.Verdict.SYSTEM, system.verdict)
        assertFalse(system.quarantine)

        val service = decide(isLaunchable = false)
        assertEquals(Quarantine.Verdict.NOT_LAUNCHABLE, service.verdict)
        assertFalse(service.quarantine)
    }

    @Test
    fun `a replacement launcher waits, because it can only become home after approval`() {
        // A launcher cannot be *the* home package until it is chosen, and a child cannot
        // choose it while it is suspended — so the first replacement launcher would leave a
        // phone with no way to pick one. The decision still suspends it: the exception above
        // is for the launcher currently in use. This test pins that limit so a later change
        // to the exception cannot silently widen it.
        assertTrue(decide(packageName = "com.example.newlauncher", isHome = false).quarantine)
    }
}
