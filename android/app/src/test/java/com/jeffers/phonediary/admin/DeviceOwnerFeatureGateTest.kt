package com.jeffers.phonediary.admin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerFeatureGateTest {
    @Test
    fun `phase gate evidence requires owner and a successful post-replacement observation`() {
        assertFalse(DeviceOwnerGateEvidence.isSufficient(isOwner = false, ownerObservedAfterReplacement = true, versionCode = 12))
        assertFalse(DeviceOwnerGateEvidence.isSufficient(isOwner = true, ownerObservedAfterReplacement = false, versionCode = 12))
        assertFalse(DeviceOwnerGateEvidence.isSufficient(isOwner = true, ownerObservedAfterReplacement = true, versionCode = 0))
        assertTrue(DeviceOwnerGateEvidence.isSufficient(isOwner = true, ownerObservedAfterReplacement = true, versionCode = 12))
    }
}
