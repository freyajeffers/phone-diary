package com.jeffers.phonediary.admin

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** One-way local parent PIN material; the clear PIN is never persisted. */
data class DeviceOwnerPinHash(
    val saltHex: String,
    val digestHex: String,
    val iterations: Int = DeviceOwnerPin.ITERATIONS,
)

object DeviceOwnerPin {
    const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private val pinPattern = Regex("\\d{4,12}")

    fun validate(pin: String): Boolean = pinPattern.matches(pin)

    fun hash(
        pin: String,
        salt: ByteArray = ByteArray(16).also(SecureRandom()::nextBytes),
    ): DeviceOwnerPinHash {
        require(validate(pin)) { "PIN must contain 4 to 12 digits" }
        return DeviceOwnerPinHash(
            saltHex = salt.toHex(),
            digestHex = derive(pin, salt, ITERATIONS).toHex(),
        )
    }

    fun verify(
        pin: String,
        stored: DeviceOwnerPinHash,
    ): Boolean {
        if (!validate(pin)) return false
        val salt = stored.saltHex.fromHex() ?: return false
        val expected = stored.digestHex.fromHex() ?: return false
        val actual = derive(pin, salt, stored.iterations)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun derive(
        pin: String,
        salt: ByteArray,
        iterations: Int,
    ): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray? {
        if (length % 2 != 0 || !matches(Regex("[0-9a-fA-F]+"))) return null
        return runCatching {
            chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }.getOrNull()
    }
}

enum class UnenrollStep {
    RESTORE_RESTRICTIONS,
    RESTORE_SYSTEM_APPS,
    RESTORE_PACKAGES,
    RESTORE_POLICY_SETTINGS,
    RESTORE_LOCK_TASK,
    RESTORE_PRIVATE_DNS,
    RESTORE_VPN,
    RESTORE_FRP,
    CLEAR_DEVICE_OWNER,
}
