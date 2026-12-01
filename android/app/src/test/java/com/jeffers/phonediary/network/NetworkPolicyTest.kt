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
    fun `FRP accounts are normalized without inventing identifiers`() {
        assertEquals(
            listOf("parent@example.test", "second@example.test"),
            FrpPolicyManager.normalizedAccounts(
                listOf(" parent@example.test ", "", "parent@example.test", "second@example.test"),
            ),
        )
    }
}
