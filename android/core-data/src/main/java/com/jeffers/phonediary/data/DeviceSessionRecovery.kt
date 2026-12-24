package com.jeffers.phonediary.data

import android.util.Log
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.HardwareDeviceKeys
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.UUID

/**
 * Produces a signed JSON request body for `POST /functions/v1/device-session` so
 * [PhoneDiaryApi] can mint a fresh GoTrue session when a refresh token is lost or revoked.
 */
fun interface DeviceSessionRecovery {
    fun buildSignedRequest(): String?
}

object DeviceSessionAssertions {
    const val DOMAIN: String = "pd.device-session.v1"

    fun canonicalMessage(
        deviceId: String,
        installId: String,
        ts: Long,
        nonce: String,
    ): ByteArray = "$DOMAIN\n$deviceId\n$installId\n$ts\n$nonce".toByteArray(Charsets.UTF_8)

    /**
     * Signs a fresh session-recovery assertion with the enrollment's enrolled identity key
     * (Android Keystore ECDSA P-256 when present, otherwise the legacy Ed25519 key).
     */
    fun buildRequest(
        enrollment: Enrollment,
        installId: String,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1_000L,
        nonce: String = "${UUID.randomUUID()}-${System.nanoTime()}",
    ): String? {
        if (enrollment.deviceId.isBlank() || installId.isBlank()) return null
        val message = canonicalMessage(enrollment.deviceId, installId, nowEpochSeconds, nonce)
        val signature = signWithEnrollmentKey(enrollment, message) ?: return null
        val signatureB64 = Base64.getEncoder().encodeToString(signature)
        return buildJsonObject {
            put("device_id", enrollment.deviceId)
            put("install_id", installId)
            put("ts", nowEpochSeconds)
            put("nonce", nonce)
            put("signature_b64", signatureB64)
        }.toString()
    }

    private fun signWithEnrollmentKey(
        enrollment: Enrollment,
        message: ByteArray,
    ): ByteArray? {
        if (enrollment.hardwareKeyAlias.isNotBlank()) {
            return runCatching {
                HardwareDeviceKeys.sign(enrollment.hardwareKeyAlias, message)
            }.onFailure { error ->
                Log.w("PD_AUTH", "hardware key signing unavailable for session recovery", error)
            }.getOrNull()
        }
        val pkcs8 = enrollment.encodedPrivateKey() ?: return null
        return try {
            val privateKey = Ed25519.keyFactory().generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            Ed25519.signature().run {
                initSign(privateKey)
                update(message)
                sign()
            }
        } catch (error: Exception) {
            Log.w("PD_AUTH", "legacy Ed25519 signing unavailable for session recovery", error)
            null
        } finally {
            pkcs8.fill(0)
        }
    }
}
