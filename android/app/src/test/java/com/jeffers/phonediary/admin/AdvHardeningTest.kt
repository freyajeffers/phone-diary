package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.EmergencySafetyFloor
import com.jeffers.phonediary.data.ManagedDevicePolicy.HardeningProfile
import com.jeffers.phonediary.guard.DialerPackages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R10-ADV8-01, R10-A4-01, R10-ADV1-01/03 and R10-ADV8-05: the decisions behind the ADV-1,
 * ADV-4 and ADV-8 half of this sweep.
 *
 * All of these are pure for the same reason: every one of them is a rule a family is trusting,
 * and a rule that can only be exercised on a provisioned handset is a rule nobody checks.
 */
class AdvHardeningTest {
    // --- R10-ADV8-01: the emergency floor

    @Test
    fun `the emergency floor covers calls, texts and the lock-screen dialer`() {
        // A call, a text to 988/741741, Text-to-911 and the emergency dialer on the lock screen.
        listOf(
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.server.telecom",
            "com.android.systemui",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
        ).forEach { pkg ->
            assertTrue("$pkg is a way out of the house", EmergencySafetyFloor.isUnblockable(pkg))
        }
    }

    @Test
    fun `resolved OEM emergency packages are also refused by hide and suspend filters`() {
        val resolved = EmergencySafetyFloor.unblockablePackages(setOf("com.oem.incall"))
        assertTrue("com.oem.incall" in resolved)
        assertEquals(setOf("com.oem.incall"), EmergencySafetyFloor.refused(setOf("com.oem.incall"), resolved))
        assertEquals(setOf("com.example.game"), EmergencySafetyFloor.permitted(setOf("com.oem.incall", "com.example.game"), resolved))
    }

    @Test
    fun `a policy cannot hide or suspend its way past the floor`() {
        val requested = setOf("com.android.dialer", "com.example.game", "com.google.android.apps.messaging")
        assertEquals(
            setOf("com.android.dialer", "com.google.android.apps.messaging"),
            EmergencySafetyFloor.refused(requested),
        )
        assertEquals(setOf("com.example.game"), EmergencySafetyFloor.permitted(requested))
    }

    @Test
    fun `the floor grows with what the device resolved and never shrinks`() {
        // A resolver that comes back empty must not take the fixed list with it.
        assertTrue(EmergencySafetyFloor.unblockablePackages(emptySet()).contains("com.android.dialer"))
        assertTrue(
            EmergencySafetyFloor.unblockablePackages(setOf("com.motorola.dialer")).contains("com.motorola.dialer"),
        )
        // A blank name is not a package and must not become a wildcard.
        assertFalse(EmergencySafetyFloor.isUnblockable("  "))
        assertTrue(EmergencySafetyFloor.isUnblockable("com.android.documentsui"))
        assertTrue(EmergencySafetyFloor.isUnblockable("com.google.android.documentsui"))
    }

    // --- R10-A4-01: only a system dialer is exempt from a pause

    @Test
    fun `an app that merely declares ACTION_DIAL does not exempt itself`() {
        val exempt =
            DialerPackages.merge(
                telecomDialer = "com.google.android.dialer",
                dialHandlers = listOf("com.google.android.dialer", "com.example.game"),
                inCallUi = emptyList(),
                systemPackages = setOf("com.google.android.dialer"),
            )
        assertTrue("the real dialer stays reachable", "com.google.android.dialer" in exempt)
        assertFalse("a co-installed game must not exempt itself", "com.example.game" in exempt)
    }

    @Test
    fun `the telecom default dialer is exempt even when it is not a system app`() {
        // A family may have chosen a dialer from the store; that choice is still the phone.
        val exempt =
            DialerPackages.merge(
                telecomDialer = "com.example.dialer",
                dialHandlers = listOf("com.example.dialer"),
                inCallUi = emptyList(),
                systemPackages = emptySet(),
            )
        assertTrue("com.example.dialer" in exempt)
    }

    // --- R10-ADV1-03: the accessibility permit list

    @Test
    fun `the accessibility lock permits ours, what was on, and system services`() {
        val permitted =
            SystemAccessLocks.permittedAccessibility(
                ownPackage = "com.jeffers.phonediary",
                enabledPackages = listOf("com.google.android.marvin.talkback"),
                systemPackages = listOf("com.android.switchaccess"),
                installed =
                    listOf(
                        "com.jeffers.phonediary",
                        "com.google.android.marvin.talkback",
                        "com.android.switchaccess",
                        "com.example.keylogger",
                    ),
            )
        assertTrue("com.jeffers.phonediary" in permitted)
        // Locking to ourselves alone would be a phone that cannot run TalkBack — an
        // accessibility control that disables accessibility is worse than the bypass it closes.
        assertTrue("com.google.android.marvin.talkback" in permitted)
        assertTrue("com.android.switchaccess" in permitted)
        assertFalse("com.example.keylogger" in permitted)
    }

    @Test
    fun `a permitted list never names a package the device does not have`() {
        // A stale list would make the DPM call fail on some images, which reads as "the policy
        // did not apply" rather than "the app was uninstalled".
        val permitted =
            SystemAccessLocks.permittedAccessibility(
                ownPackage = "com.jeffers.phonediary",
                enabledPackages = listOf("com.gone.service"),
                systemPackages = emptyList(),
                installed = listOf("com.jeffers.phonediary"),
            )
        assertEquals(listOf("com.jeffers.phonediary"), permitted)
    }

    // --- R10-ADV1-01: secondary profiles

    @Test
    fun `one user is not an extra profile`() {
        assertEquals(0, SecondaryProfileWatch.extraUsers(1))
        assertEquals(1, SecondaryProfileWatch.extraUsers(2))
        // A platform that answers nonsense must not produce a negative count.
        assertEquals(0, SecondaryProfileWatch.extraUsers(0))
    }

    // --- R10-ADV8-05: the graduation date is a promise

    @Test
    fun `a date that has arrived may release the phone and one that has not may not`() {
        val now =
            java.time.Instant
                .parse("2030-06-15T12:00:00Z")
                .toEpochMilli()

        val arrived = GraduationGate.decision("2030-06-15", now)
        assertTrue(arrived is GraduationGate.Decision.MayGraduate)
        val tomorrow = GraduationGate.decision("2030-06-16", now)
        assertTrue(tomorrow is GraduationGate.Decision.NotYet)
        assertEquals(GraduationGate.Decision.NotSet, GraduationGate.decision(null, now))
        assertEquals(GraduationGate.Decision.NotSet, GraduationGate.decision("when she is ready", now))
    }

    @Test
    fun `a later policy cannot move a date that was already promised`() {
        val now =
            java.time.Instant
                .parse("2027-01-01T00:00:00Z")
                .toEpochMilli()
        assertEquals(
            GraduationGate.Binding.Bind,
            GraduationGate.bindingAllowed(stored = null, incoming = "2030-06-15", nowMillis = now),
        )
        assertEquals(
            GraduationGate.Binding.AlreadyBound,
            GraduationGate.bindingAllowed(stored = "2030-06-15", incoming = "2030-06-15", nowMillis = now),
        )
        // The whole point: "another year" is not a change the parent gets to make.
        assertEquals(
            GraduationGate.Binding.RefusedExtension,
            GraduationGate.bindingAllowed(stored = "2030-06-15", incoming = "2031-06-15", nowMillis = now),
        )
        assertEquals(
            GraduationGate.Binding.RefusedExtension,
            GraduationGate.bindingAllowed(stored = "2030-06-15", incoming = "2029-06-15", nowMillis = now),
        )
    }

    @Test
    fun `a date beyond five years is not a promise anyone can keep`() {
        val now =
            java.time.Instant
                .parse("2027-01-01T00:00:00Z")
                .toEpochMilli()
        assertEquals(
            GraduationGate.Binding.RefusedTooFar,
            GraduationGate.bindingAllowed(stored = null, incoming = "2040-06-15", nowMillis = now),
        )
        assertEquals(
            GraduationGate.Binding.Bind,
            GraduationGate.bindingAllowed(stored = null, incoming = "2031-12-31", nowMillis = now),
        )
        // A policy that names no usable date changes nothing, which is not a refusal.
        assertEquals(
            GraduationGate.Binding.Ignore,
            GraduationGate.bindingAllowed(stored = "2030-06-15", incoming = null, nowMillis = now),
        )
    }

    // --- R10-ADV1-02: the enforcement default

    @Test
    fun `a managed phone suspends rather than draws over by default`() {
        // An overlay is a window the child can dismiss from recents, a second display or PiP;
        // a suspended package cannot be started at all.
        assertEquals(
            com.jeffers.phonediary.data.ManagedDevicePolicy.EnforcementMode.SUSPEND,
            com.jeffers.phonediary.data
                .ManagedDevicePolicy()
                .enforcementMode,
        )
        assertEquals(
            HardeningProfile.STANDARD,
            com.jeffers.phonediary.data
                .ManagedDevicePolicy()
                .hardeningProfile,
        )
    }
}
