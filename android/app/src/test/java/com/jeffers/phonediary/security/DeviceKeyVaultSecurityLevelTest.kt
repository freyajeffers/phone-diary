package com.jeffers.phonediary.security

import android.security.keystore.KeyProperties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R9-CR-09: a release build refuses a wrapping key that is not in secure hardware.
 *
 * The vault used to catch every Keystore failure and quietly generate a TEE key, so a
 * phone that could not use its StrongBox ran on a weaker key with one log line and no
 * way to tell the two apart. Android Keystore does not exist on the JVM, so the rule is
 * pinned here through the two pure decisions it was split into: how `KeyInfo`'s level is
 * read, and whether a level is acceptable to a given build type.
 */
class DeviceKeyVaultSecurityLevelTest {
    @Test
    fun `the platform's level is read as itself`() {
        assertEquals(
            DeviceKeyVault.SecurityLevel.STRONGBOX,
            DeviceKeyVault.securityLevelOf(KeyProperties.SECURITY_LEVEL_STRONGBOX),
        )
        assertEquals(
            DeviceKeyVault.SecurityLevel.TRUSTED_ENVIRONMENT,
            DeviceKeyVault.securityLevelOf(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT),
        )
        assertEquals(
            DeviceKeyVault.SecurityLevel.SOFTWARE,
            DeviceKeyVault.securityLevelOf(KeyProperties.SECURITY_LEVEL_SOFTWARE),
        )
    }

    @Test
    fun `an unknown level is never read as hardware`() {
        assertEquals(
            "only an explicit strong answer counts as one",
            DeviceKeyVault.SecurityLevel.SOFTWARE,
            DeviceKeyVault.securityLevelOf(-1),
        )
        assertEquals(DeviceKeyVault.SecurityLevel.SOFTWARE, DeviceKeyVault.securityLevelOf(Int.MAX_VALUE))
    }

    @Test
    fun `a release build refuses the TEE, a debug build allows it`() {
        assertTrue(
            "StrongBox is always acceptable",
            DeviceKeyVault.permitted(DeviceKeyVault.SecurityLevel.STRONGBOX, allowFallback = false),
        )
        assertFalse(
            "a release build on a TEE key is the silent downgrade R9-CR-09 names",
            DeviceKeyVault.permitted(DeviceKeyVault.SecurityLevel.TRUSTED_ENVIRONMENT, allowFallback = false),
        )
        assertTrue(
            "a debug build on an emulator has no StrongBox and must still run",
            DeviceKeyVault.permitted(DeviceKeyVault.SecurityLevel.TRUSTED_ENVIRONMENT, allowFallback = true),
        )
    }

    @Test
    fun `a software key is refused in every build type`() {
        assertFalse(DeviceKeyVault.permitted(DeviceKeyVault.SecurityLevel.SOFTWARE, allowFallback = false))
        assertFalse(
            "this is not a fallback, it is a downgrade",
            DeviceKeyVault.permitted(DeviceKeyVault.SecurityLevel.SOFTWARE, allowFallback = true),
        )
    }

    @Test
    fun `the default is to refuse`() {
        assertEquals(
            "the process that has not configured itself is a release process",
            false,
            DeviceKeyVault.allowNonStrongBoxFallback,
        )
    }

    @Test
    fun `the refusal names the level it found`() {
        val error = DeviceKeyVault.InsecureKeyStore(DeviceKeyVault.SecurityLevel.SOFTWARE)

        assertEquals(DeviceKeyVault.SecurityLevel.SOFTWARE, error.level)
        assertTrue(error.message!!.contains("SOFTWARE"))
    }
}
