package com.jeffers.phonediary.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PublicKey
import java.security.cert.Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * Proves what hardware this phone is, to a server that does not trust it (§19.3).
 *
 * The device's Ed25519 identity lives in software (see [DeviceKeyVault]); Android does not
 * reliably hold Ed25519 keys in the Keystore on every supported API level. Attestation is
 * therefore a second, separate key: an EC P-256 key generated *inside* the Keystore with
 * an attestation challenge, so the certificate chain Android hands back is signed by the
 * device's keymaster and states the security level it was created at.
 *
 * The challenge is what makes the chain fresh. Without it a chain is a permanent
 * credential that can be copied from a real phone and replayed from an emulator; with it,
 * the key only exists for the challenge it was created with, and a chain the server did
 * not ask for answers nothing.
 *
 * Nothing here is persisted. The key is regenerated for each challenge (an alias can only
 * hold one key, and reusing one would reuse its chain), and the private half never leaves
 * the Keystore — the app cannot export it even if it wanted to.
 */
object KeyAttestation {
    private const val TAG = "PD_ATTEST"
    private const val ALIAS = "pd_attest_key"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val CURVE = "secp256r1"

    /** A challenge shorter than this is not a challenge; the server issues 32 bytes. */
    private const val MIN_CHALLENGE_BYTES = 16

    /** What an attestation attempt produced, or why it could not. */
    sealed interface Outcome {
        /**
         * @param chainPem leaf first, as PEM blocks.
         * @param publicKeyPem the attested key's SPKI, so a caller can log an identity
         *   without shipping the chain anywhere.
         */
        data class Attested(
            val chainPem: List<String>,
            val publicKeyPem: String,
        ) : Outcome

        /**
         * No attestation is possible on this device or OS build. This is a normal state
         * — an emulator, a device whose vendor disabled keymaster attestation, a Keystore
         * that refused — and the caller enrolls without one rather than failing pairing.
         */
        data class Unavailable(
            val reason: String,
        ) : Outcome
    }

    /**
     * Generates an attested key for [challenge] and returns its certificate chain.
     *
     * StrongBox is attempted first because it is a separate security chip whose
     * attestation says `strongbox`; devices without it throw, and the TEE is the honest
     * fallback. Device properties are requested and then dropped: including the hardware
     * serial in the chain is what binds it to *this* handset, and some vendors reject the
     * request while still producing a perfectly good TEE chain.
     *
     * Blocking and Keystore-bound: call it off the main thread.
     */
    fun attest(challenge: ByteArray): Outcome {
        if (challenge.size < MIN_CHALLENGE_BYTES) return Outcome.Unavailable("challenge too short")

        val attempts =
            listOf(
                Attempt(strongBox = true, withDeviceProperties = true),
                Attempt(strongBox = false, withDeviceProperties = true),
                Attempt(strongBox = false, withDeviceProperties = false),
            )
        var lastFailure = "keystore unavailable"

        for (attempt in attempts) {
            val chain =
                runCatching { generate(challenge, attempt) }.getOrElse { error ->
                    lastFailure = error.javaClass.simpleName + ": " + (error.message ?: "no detail")
                    null
                }
            if (chain != null && chain.isNotEmpty()) {
                return Outcome.Attested(
                    chainPem = chainToPem(chain.map { it.encoded }),
                    publicKeyPem = publicKeyPem(chain.first().publicKey),
                )
            }
        }

        Log.i(TAG, "key attestation unavailable: $lastFailure")
        return Outcome.Unavailable(lastFailure)
    }

    /**
     * Deletes the attested key. The chain it produced stays valid at the server; the key
     * only matters if someone asks for a fresh attestation.
     */
    fun clear() {
        runCatching {
            keyStore().deleteEntry(ALIAS)
        }
    }

    private data class Attempt(
        val strongBox: Boolean,
        val withDeviceProperties: Boolean,
    )

    @Suppress("TooGenericExceptionCaught")
    private fun generate(
        challenge: ByteArray,
        attempt: Attempt,
    ): Array<Certificate>? {
        val store = keyStore()
        // An alias holds one key. Regenerating under an existing alias would keep the old
        // chain, which answers the old challenge — so the key is always removed first.
        if (store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)

        val builder =
            KeyGenParameterSpec
                .Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec(CURVE))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setAttestationChallenge(challenge)

        // Public API since API 26; some vendors refuse it on keys that cannot carry the
        // serial, which is why the attempt after this one asks for it without the IDs.
        if (attempt.withDeviceProperties) builder.setDevicePropertiesAttestationIncluded(true)
        if (attempt.strongBox) builder.setIsStrongBoxBacked(true)

        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
        generator.initialize(builder.build())
        generator.generateKeyPair()

        return store.getCertificateChain(ALIAS)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    /**
     * PEM for one encoded certificate.
     *
     * 64 characters per line with a trailing newline is the form every other tool in this
     * project reads ([DeviceKeys.publicKeyPem] writes the same shape), and the server
     * splits on the BEGIN/END markers rather than on line length.
     */
    fun pemOf(encodedCertificate: ByteArray): String {
        val base64 = Base64.getEncoder().encodeToString(encodedCertificate)
        return buildString {
            appendLine("-----BEGIN CERTIFICATE-----")
            base64.chunked(64).forEach { appendLine(it) }
            appendLine("-----END CERTIFICATE-----")
        }.trimEnd() + "\n"
    }

    /** PEM for a whole chain, leaf first. */
    fun chainToPem(encodedChain: List<ByteArray>): List<String> = encodedChain.map(::pemOf)

    /** The attested key's `SubjectPublicKeyInfo`, in the same PEM shape as the device key. */
    fun publicKeyPem(publicKey: PublicKey): String {
        val base64 = Base64.getEncoder().encodeToString(publicKey.encoded)
        return buildString {
            appendLine("-----BEGIN PUBLIC KEY-----")
            base64.chunked(64).forEach { appendLine(it) }
            appendLine("-----END PUBLIC KEY-----")
        }.trimEnd() + "\n"
    }
}
