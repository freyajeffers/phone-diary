package com.jeffers.phonediary.security

import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.Provider
import java.security.Security

/**
 * Regression test for a bug only the device found.
 *
 * Android pre-registers a provider named `BC` that has no Ed25519. Code that
 * calls `Security.addProvider(BouncyCastleProvider())` and then
 * `getInstance("Ed25519", "BC")` therefore gets the platform's stripped provider
 * and throws:
 *
 *     java.security.NoSuchAlgorithmException: no such algorithm: Ed25519 for provider BC
 *
 * The JVM has no such provider, so unit tests passed while every real device
 * failed at pairing. This test recreates the Android condition by occupying the
 * `BC` name with a provider that offers nothing.
 */
class Ed25519ProviderTest {

    @Test
    fun `key generation works when the BC name is already taken by a provider without Ed25519`() {
        val original = Security.getProvider("BC")
        try {
            original?.let { Security.removeProvider("BC") }
            Security.addProvider(object : Provider("BC", 1.0, "stripped stand-in, no services") {})

            val keys = DeviceKeys.generate()
            val message = "canonical policy bytes".toByteArray()
            val signature = DeviceKeys.sign(keys, message)

            assertTrue(
                "a keypair generated under a squatted BC name must still sign and verify",
                PolicyVerifier.verify(DeviceKeys.publicKeyPem(keys), message, signature),
            )
        } finally {
            Security.removeProvider("BC")
            original?.let { Security.addProvider(it) }
        }
    }
}
