package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.ManagedDevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drift, as a set of differences.
 *
 * The rule under test is one-directional: a restriction the policy asks for and the phone
 * does not carry is drift, and a restriction the phone carries that the policy never asked
 * for is not — it may belong to another administrator, and removing it would be this app
 * deciding it knows better than the phone.
 */
class PolicyDriftTest {
    private val policy =
        ManagedDevicePolicy(
            hardeningProfile = ManagedDevicePolicy.HardeningProfile.STANDARD,
            lockDebugging = true,
            lockFactoryReset = false,
            autoUpdate = true,
            privateDnsHost = "family.example.test",
            vpnPackage = "com.example.vpn",
            lockTethering = true,
        )

    private fun desired(accessibility: Boolean = false) = PolicyDrift.desired(policy, accessibility)

    private fun actual(
        restrictions: Set<String> = desired().restrictions,
        privateDns: String = "family.example.test",
        vpn: String = "com.example.vpn",
        accessibility: Boolean = false,
    ) = ActualDeviceState(
        restrictions = restrictions,
        privateDnsHost = privateDns,
        vpnPackage = vpn,
        accessibilityServiceEnabled = accessibility,
    )

    @Test
    fun `a phone carrying the policy is not drifting`() {
        assertEquals(emptyList<String>(), PolicyDrift.diff(desired(), actual()))
    }

    @Test
    fun `a restriction the policy asks for but the phone lost is named`() {
        val missing = desired().restrictions - "no_debugging_features"
        assertEquals(
            listOf("restriction:no_debugging_features"),
            PolicyDrift.diff(desired(), actual(restrictions = missing)),
        )
    }

    @Test
    fun `an extra restriction is left alone, because it may not be ours`() {
        assertEquals(
            emptyList<String>(),
            PolicyDrift.diff(desired(), actual(restrictions = desired().restrictions + "no_sms")),
        )
    }

    @Test
    fun `private DNS, VPN and the accessibility service are each their own difference`() {
        assertEquals(listOf("private_dns"), PolicyDrift.diff(desired(), actual(privateDns = "")))
        assertEquals(listOf("vpn"), PolicyDrift.diff(desired(), actual(vpn = "")))
        assertEquals(
            listOf("accessibility_service"),
            PolicyDrift.diff(desired(accessibility = true), actual(accessibility = false)),
        )
        // When the policy does not need the service, a switched-off service is not drift.
        assertEquals(emptyList<String>(), PolicyDrift.diff(desired(accessibility = false), actual(accessibility = false)))
    }

    @Test
    fun `every difference is listed, in a stable order`() {
        val differences =
            PolicyDrift.diff(
                desired(accessibility = true),
                ActualDeviceState(
                    restrictions = desired().restrictions - setOf("no_debugging_features", "no_add_user"),
                    privateDnsHost = "",
                    vpnPackage = "",
                    accessibilityServiceEnabled = false,
                ),
            )
        assertEquals(
            listOf("restriction:no_add_user", "restriction:no_debugging_features", "private_dns", "vpn", "accessibility_service"),
            differences,
        )
    }

    @Test
    fun `the desired state comes from the same decisions the applier uses`() {
        val state = desired()
        assertTrue("no_debugging_features" in state.restrictions)
        assertTrue("no_config_private_dns" in state.restrictions)
        assertTrue("no_config_vpn" in state.restrictions)
        assertTrue("no_config_tethering" in state.restrictions)
        // Updater ready, standard profile: sideloading is closed because the updater exists.
        assertTrue("no_install_unknown_sources_globally" in state.restrictions)
    }
}
