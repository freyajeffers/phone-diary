package com.jeffers.phonediary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPolicyTest {
    @Test
    fun `private DNS accepts RFC 1123 hostnames and rejects URLs IPs and whitespace`() {
        assertTrue(PrivateDnsManager.isValidHostname("family.example.test"))
        assertTrue(PrivateDnsManager.isValidHostname("dns-01.family.example.test"))
        assertFalse(PrivateDnsManager.isValidHostname("https://family.example.test"))
        assertFalse(PrivateDnsManager.isValidHostname("1.1.1.1"))
        assertFalse(PrivateDnsManager.isValidHostname("family.example.test/"))
        assertFalse(PrivateDnsManager.isValidHostname("family example.test"))
        assertFalse(PrivateDnsManager.isValidHostname("-family.example.test"))
    }

    @Test
    fun `VPN lockdown always exempts Phone Diary and preserves configured allowlist`() {
        assertEquals(
            setOf("com.jeffers.phonediary", "com.example.sync"),
            AlwaysOnVpnCoordinator.effectiveLockdownAllowlist(
                configured = setOf("com.example.sync"),
                lockdown = true,
            ),
        )
        assertTrue(
            AlwaysOnVpnCoordinator.effectiveLockdownAllowlist(emptySet(), lockdown = false).isEmpty(),
        )
    }

    @Test
    fun `private DNS fallback only activates for captive portals`() {
        assertTrue(PrivateDnsManager.shouldFallback(captivePortal = true, validated = false))
        assertFalse(PrivateDnsManager.shouldFallback(captivePortal = false, validated = false))
        assertFalse(PrivateDnsManager.shouldFallback(captivePortal = true, validated = true))
    }

    @Test
    fun `private DNS restore waits for validated connectivity`() {
        assertTrue(PrivateDnsManager.shouldRestore(fallbackActive = true, validated = true))
        assertFalse(PrivateDnsManager.shouldRestore(fallbackActive = true, validated = false))
        assertFalse(PrivateDnsManager.shouldRestore(fallbackActive = false, validated = true))
    }

    @Test
    fun `private DNS fallback expires inside a five to fifteen minute ceiling`() {
        // R10-NET-02: the first restore attempt is ten minutes in, and the ceiling is fifteen.
        // A window that the downgrade could extend is not a window, so both numbers are pinned:
        // the delay inside the ceiling the audit asks for, and the ceiling itself.
        assertEquals(10L * 60L * 1000L, PrivateDnsManager.FALLBACK_DELAY_MS)
        assertEquals(15L * 60L * 1000L, PrivateDnsManager.CEILING_MS)
        assertTrue(PrivateDnsManager.FALLBACK_DELAY_MS in 5L * 60L * 1000L..15L * 60L * 1000L)
    }

    @Test
    fun `private DNS fallback is capped to three attempts per monotonic hour`() {
        assertTrue(
            PrivateDnsManager.fallbackAllowed(
                count = 2,
                windowStartedElapsedMs = 1_000L,
                nowElapsedMs = 1_000L + 30 * 60_000L,
            ),
        )
        assertFalse(
            PrivateDnsManager.fallbackAllowed(
                count = PrivateDnsManager.MAX_FALLBACKS_PER_HOUR,
                windowStartedElapsedMs = 1_000L,
                nowElapsedMs = 1_000L + 30 * 60_000L,
            ),
        )
        assertTrue(
            PrivateDnsManager.fallbackAllowed(
                count = PrivateDnsManager.MAX_FALLBACKS_PER_HOUR,
                windowStartedElapsedMs = 1_000L,
                nowElapsedMs = 1_000L + PrivateDnsManager.FALLBACK_WINDOW_MS,
            ),
        )
    }

    @Test
    fun `FRP accounts are normalized without inventing identifiers`() {
        assertEquals(
            listOf("parent@example.test", "second@example.test"),
            FrpPolicyManager.normalizedAccounts(
                listOf(" parent@example.test ", "", "parent@example.test", "second@example.test"),
            ),
        )
    }

    @Test
    fun `offboarding network plan preserves captured transport controls`() {
        val plan =
            NetworkTeardownPolicy.fromBaselines(
                privateDns =
                    com.jeffers.phonediary.admin.DeviceOwnerPrivateDnsBaseline(
                        mode = android.app.admin.DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME,
                        host = "dns.family.example",
                    ),
                vpn =
                    com.jeffers.phonediary.admin.DeviceOwnerVpnBaseline(
                        packageName = "com.example.vpn",
                        lockdown = true,
                        lockdownAllowlist = setOf("com.example.sync"),
                    ),
                frp =
                    com.jeffers.phonediary.admin.DeviceOwnerFrpBaseline(
                        enabled = true,
                        accountIds = listOf("parent@example.test"),
                    ),
            )

        assertEquals(android.app.admin.DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME, plan.privateDnsMode)
        assertEquals("dns.family.example", plan.privateDnsHost)
        assertEquals("com.example.vpn", plan.vpnPackage)
        assertTrue(plan.vpnLockdown)
        assertEquals(setOf("com.example.sync"), plan.vpnAllowlist)
        assertTrue(plan.frpEnabled)
        assertEquals(listOf("parent@example.test"), plan.frpAccounts)
    }
}
