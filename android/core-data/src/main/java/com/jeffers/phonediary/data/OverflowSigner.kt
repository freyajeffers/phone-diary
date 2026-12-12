package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.security.DeviceKeyVault
import com.jeffers.phonediary.security.Ed25519
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * Signs a queue-overflow summary with this phone's own key.
 *
 * The count a parent reads is a claim about what the phone lost, and the phone is also the
 * thing that lost it. A signature does not make the claim true — a compromised phone can lie
 * about its own queue — but it binds the claim to an identity that can be checked later
 * against the same key the family enrolled, which is the difference between "a number in a
 * payload" and evidence a verifier can attribute (`W12-02E`).
 *
 * Separate from [EventStore] so the signing can be injected in a test and so the queue does
 * not grow a Keystore dependency of its own.
 */
fun interface OverflowSigner {
    /** @return (key fingerprint, base64 signature), or null when this phone cannot sign. */
    fun sign(message: ByteArray): Pair<String, String>?
}

/**
 * The production signer: the same Ed25519 identity that signs this device's uploads.
 *
 * Best-effort by design. An overflow receipt that cannot be signed is still worth queueing —
 * the count is the part a parent needs — so a phone with an unreadable Keystore entry loses
 * the attribution and keeps the receipt.
 */
class DeviceOverflowSigner(
    private val context: Context,
) : OverflowSigner {
    override fun sign(message: ByteArray): Pair<String, String>? =
        runCatching {
            val enrollment = DeviceStore(context).load() ?: return null
            val pkcs8 =
                if (enrollment.wrappedPrivateKey.isNotBlank()) {
                    DeviceKeyVault.unwrap(enrollment.wrappedPrivateKey)
                } else {
                    // A legacy enrollment that still holds the unwrapped key. It is the same
                    // identity the device store was migrated from, so it signs the same way.
                    Base64.getDecoder().decode(enrollment.privateKeyPkcs8Base64 ?: return null)
                }
            val private = Ed25519.keyFactory().generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            val signature =
                Ed25519.signature().run {
                    initSign(private)
                    update(message)
                    sign()
                }
            enrollment.keyFingerprint to Base64.getEncoder().encodeToString(signature)
        }.onFailure { error ->
            Log.i(TAG, "queue-overflow receipt could not be signed: ${error.message}")
        }.getOrNull()

    private companion object {
        const val TAG = "PD_EVENTS"
    }
}
