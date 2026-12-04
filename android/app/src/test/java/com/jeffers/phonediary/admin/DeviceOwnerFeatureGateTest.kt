package com.jeffers.phonediary.admin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerFeatureGateTest {
    @Test
    fun `phase gate evidence requires owner replacement and configured offboarding PIN`() {
        assertFalse(
            DeviceOwnerGateEvidence.isSufficient(
                isOwner = false,
                ownerObservedAfterReplacement = true,
                versionCode = 12,
                offboardingPinConfigured = true,
            ),
        )
        assertFalse(
            DeviceOwnerGateEvidence.isSufficient(
                isOwner = true,
                ownerObservedAfterReplacement = false,
                versionCode = 12,
                offboardingPinConfigured = true,
            ),
        )
        assertFalse(
            DeviceOwnerGateEvidence.isSufficient(
                isOwner = true,
                ownerObservedAfterReplacement = true,
                versionCode = 0,
                offboardingPinConfigured = true,
            ),
        )
        assertFalse(
            DeviceOwnerGateEvidence.isSufficient(
                isOwner = true,
                ownerObservedAfterReplacement = true,
                versionCode = 12,
                offboardingPinConfigured = false,
            ),
        )
        assertTrue(
            DeviceOwnerGateEvidence.isSufficient(
                isOwner = true,
                ownerObservedAfterReplacement = true,
                versionCode = 12,
                offboardingPinConfigured = true,
            ),
        )
    }
}
