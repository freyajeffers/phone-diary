package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.ManagedDevicePolicy.HardeningProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerStatusEvidenceTest {
    @Test
    fun `management status exposes hardening tier and verified affiliation`() {
        val status =
            DeviceOwnerStatus(
                isOwner = true,
                phase1Verified = true,
                restrictions = emptyList(),
                uninstallBlocked = true,
                userControlDisabled = true,
                suspendedPackages = emptyList(),
                hiddenPackages = emptyList(),
                lockTaskPackages = emptyList(),
                privateDns = "automatic",
                vpn = "",
                frpAccounts = 1,
                hardeningProfile = HardeningProfile.STRICT,
                affiliationIds = setOf(DeviceOwnerDecision.AFFILIATION_ID),
                expectedAffiliationId = DeviceOwnerDecision.AFFILIATION_ID,
            )

        assertEquals(HardeningProfile.STRICT, status.hardeningProfile)
        assertTrue(status.affiliationVerified)
        assertFalse(status.copy(affiliationIds = emptySet()).affiliationVerified)
    }
}
