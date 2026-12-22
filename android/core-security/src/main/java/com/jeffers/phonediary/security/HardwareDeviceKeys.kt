package com.jeffers.phonediary.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Hardware-held device identity. The private key never has an exportable encoding. */
object HardwareDeviceKeys {
    const val ALGORITHM = "ECDSA-P256"
    private const val CURVE = "secp256r1"
    private const val STORE = "AndroidKeyStore"
    private const val PURPOSES = KeyProperties.PURPOSE_SIGN

    data class Identity(
        val alias: String,
        val publicKey: PublicKey,
        val strongBox: Boolean,
    )

    fun create(alias: String): Identity {
        require(alias.matches(Regex("[A-Za-z0-9._-]{1,80}"))) { "invalid device key alias" }
        val store = keyStore()
        if (store.containsAlias(alias)) store.deleteEntry(alias)
        var strongBox = true
        val generator =
            runCatching { newGenerator(alias, true) }.getOrElse {
                strongBox = false
                newGenerator(alias, false)
            }
        generator.generateKeyPair()
        val publicKey = store.getCertificate(alias)?.publicKey ?: error("device key certificate missing")
        return Identity(alias, publicKey, strongBox)
    }

    /**
     * The key for [alias], creating it only if this phone has none.
     *
     * [create] always replaces the entry, and it is called before the server is asked
     * anything -- so a pairing attempt that fails (wrong code, no network, a refused
     * re-enrollment) used to destroy the key of the working enrollment it was going to
     * replace, leaving a paired phone whose proofs can never sign again. Adopting an
     * existing alias instead makes a failed attempt harmless and a successful one
     * deliberate.
     */
    fun ensure(alias: String): Identity {
        require(alias.matches(Regex("[A-Za-z0-9._-]{1,80}"))) { "invalid device key alias" }
        val existing =
            runCatching {
                val certificate = keyStore().getCertificate(alias)
                if (certificate == null) null else Identity(alias, certificate.publicKey, strongBox = false)
            }.getOrNull()
        return existing ?: create(alias)
    }

    fun publicKey(alias: String): PublicKey {
        val certificate = keyStore().getCertificate(alias)
        return certificate?.publicKey ?: error("device key not found")
    }

    fun sign(
        alias: String,
        message: ByteArray,
    ): ByteArray {
        val privateKey = keyStore().getKey(alias, null) as? PrivateKey ?: error("device key not found")
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message)
            sign()
        }
    }

    fun publicKeyPem(publicKey: PublicKey): String {
        val encoded = Base64.getEncoder().encodeToString(publicKey.encoded)
        return buildString {
            appendLine("-----BEGIN PUBLIC KEY-----")
            encoded.chunked(64).forEach(::appendLine)
            appendLine("-----END PUBLIC KEY-----")
        }
    }

    fun fingerprint(publicKey: PublicKey): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(publicKey.encoded)
            .joinToString(":") { "%02x".format(it) }

    fun delete(alias: String) {
        runCatching { keyStore().deleteEntry(alias) }
    }

    private fun newGenerator(
        alias: String,
        strongBox: Boolean,
    ): KeyPairGenerator {
        val spec =
            KeyGenParameterSpec
                .Builder(alias, PURPOSES)
                .setAlgorithmParameterSpec(ECGenParameterSpec(CURVE))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .apply { if (strongBox) setIsStrongBoxBacked(true) }
                .build()
        return KeyPairGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
            .apply { initialize(spec) }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(STORE).apply { load(null) }
}
