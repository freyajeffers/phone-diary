package com.jeffers.phonediary.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Log
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wraps the device's Ed25519 private key with a Keystore key.
 *
 * Android Keystore does not reliably hold Ed25519 keys on every API level the
 * app supports, so the curve key itself stays in software — but it is never
 * stored in the clear. The wrapping key lives in the Keystore, is non-exportable,
 * and is hardware-backed where the device has it (StrongBox, falling back to the
 * TEE). Copying `device.json` off the device therefore yields ciphertext that
 * cannot be decrypted anywhere else.
 *
 * This is what "Keystore-wrapped" means in the README: an attacker with
 * filesystem access needs code execution inside the app's sandbox to abuse the
 * key, not just a file copy.
 */
object DeviceKeyVault {
    private const val TAG = "PD_VAULT"
    private const val KEY_ALIAS = "pd_device_key_wrap"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    /** True when the wrapped key can actually be unwrapped on this device. */
    fun isAvailable(): Boolean =
        runCatching {
            wrappingKey()
            true
        }.getOrDefault(false)

    /**
     * @return base64(iv || ciphertext) — one string, safe for JSON.
     */
    fun wrap(plaintext: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val ciphertext = cipher.doFinal(plaintext)
        val combined = cipher.iv + ciphertext
        return Base64.getEncoder().encodeToString(combined)
    }

    fun unwrap(wrappedBase64: String): ByteArray {
        val combined = Base64.getDecoder().decode(wrappedBase64)
        require(combined.size > IV_BYTES) { "wrapped key is too short" }

        val iv = combined.copyOfRange(0, IV_BYTES)
        val ciphertext = combined.copyOfRange(IV_BYTES, combined.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    /**
     * Gets or creates the wrapping key.
     *
     * StrongBox is attempted first because it is a separate security chip;
     * devices without it throw, and the key is created in the TEE instead. The
     * attempt is retried once without StrongBox rather than silently downgrading
     * on every launch.
     *
     * Any keystore failure means this device cannot use the StrongBox; falling
     * back to the TEE is the only safe answer, so the catch is deliberately broad.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun wrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        return try {
            generate(strongBox = true)
        } catch (e: StrongBoxUnavailableException) {
            Log.i(TAG, "StrongBox unavailable; using the TEE", e)
            generate(strongBox = false)
        } catch (e: Exception) {
            // Any other keystore failure still falls back to the TEE: a device with an
            // unusable StrongBox must not lose its backup key entirely.
            Log.w(TAG, "StrongBox key generation failed; using the TEE", e)
            generate(strongBox = false)
        }
    }

    private fun generate(strongBox: Boolean): SecretKey {
        val builder =
            KeyGenParameterSpec
                .Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // No user-authentication requirement: the guard must be able to read
                // the policy and sign while the phone is simply being used.
                .setUserAuthenticationRequired(false)

        if (strongBox) {
            builder.setIsStrongBoxBacked(true)
        }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(builder.build())
        return generator.generateKey()
    }

    /** Deletes the wrapping key. Any stored ciphertext becomes unreadable. */
    fun destroy() {
        runCatching {
            KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(KEY_ALIAS)
        }
    }
}
