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

/** True when [this] enrollment carries a local signing key that can mint a fresh session. */
fun Enrollment.hasDeviceSigningKey(): Boolean =
    deviceId.isNotBlank() &&
        (
            hardwareKeyAlias.isNotBlank() ||
                wrappedPrivateKey.isNotBlank() ||
                !privateKeyPkcs8Base64.isNullOrBlank()
        )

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
            runCatching {
                val privateKey = Ed25519.keyFactory().generatePrivate(PKCS8EncodedKeySpec(pkcs8))
                Ed25519.signature().run {
                    initSign(privateKey)
                    update(message)
                    sign()
                }
            }.onFailure { error ->
                Log.w("PD_AUTH", "legacy Ed25519 signing unavailable for session recovery", error)
            }.getOrNull()
        } finally {
            pkcs8.fill(0)
        }
    }
}

internal fun executeTokenRefresh(
    refresh: String,
    post: (path: String, body: String) -> String,
    parse: (raw: String) -> Session?,
): Session {
    val body = buildJsonObject { put("refresh_token", refresh) }.toString()
    val raw =
        try {
            post("/auth/v1/token?grant_type=refresh_token", body)
        } catch (e: ApiException) {
            val transport =
                e.error == ApiError.UNKNOWN ||
                    e.error == ApiError.RATE_LIMITED ||
                    e.error == ApiError.PAYLOAD_TOO_LARGE
            val refused =
                if (!transport) {
                    ApiException(
                        ApiError.AUTH_REFRESH_FAILED,
                        "the refresh token was refused: ${e.message}",
                        rawCode = e.rawCode,
                        cause = e,
                    )
                } else {
                    e
                }
            Log.e("PD_AUTH", "refresh failed: ${refused.error} (${refused.message})")
            throw refused
        }
    val renewed =
        parse(raw)
            ?: throw ApiException(
                ApiError.AUTH_SESSION_INVALID,
                "the refresh answer carried no session",
            )
    val merged = renewed.copy(refreshToken = renewed.refreshToken ?: refresh)
    merged.unusableException()?.let { unusable ->
        Log.e("PD_AUTH", "refresh returned an unusable session; keeping the stored one")
        throw unusable
    }
    return merged
}

internal fun executeDeviceSessionRecovery(
    recovery: DeviceSessionRecovery,
    post: (path: String, body: String) -> String,
    parse: (raw: String) -> Session?,
): Session? {
    val body = recovery.buildSignedRequest() ?: return null
    val raw =
        try {
            post("/functions/v1/device-session", body)
        } catch (e: ApiException) {
            val mapped =
                when (e.error) {
                    ApiError.UNKNOWN,
                    ApiError.RATE_LIMITED,
                    ApiError.FORBIDDEN,
                    -> e
                    ApiError.PAYLOAD_TOO_LARGE ->
                        ApiException(
                            ApiError.UNKNOWN,
                            "the device-session response was oversized: ${e.message}",
                            rawCode = e.rawCode,
                            cause = e,
                        )
                    else ->
                        ApiException(
                            ApiError.AUTH_REFRESH_FAILED,
                            "device-session recovery refused: ${e.message}",
                            rawCode = e.rawCode,
                            cause = e,
                        )
                }
            throw mapped
        }
    val recovered =
        parse(raw)
            ?: throw ApiException(
                ApiError.AUTH_SESSION_INVALID,
                "the device-session answer carried no session",
            )
    recovered.unusableException()?.let { throw it }
    return recovered
}

internal fun executeRefreshOrRecovery(
    refresh: String?,
    recovery: DeviceSessionRecovery?,
    post: (path: String, body: String) -> String,
    parse: (raw: String) -> Session?,
): Pair<Session?, ApiException?> {
    var result: Session? = null
    var failure: ApiException? = null
    if (refresh != null) {
        try {
            result = executeTokenRefresh(refresh, post, parse)
        } catch (e: ApiException) {
            failure = e
        }
    }
    val shouldRecover =
        result == null &&
            recovery != null &&
            (
                refresh == null ||
                    failure?.error == ApiError.AUTH_REFRESH_FAILED ||
                    failure?.error == ApiError.AUTH_SESSION_INVALID
            )
    if (shouldRecover) {
        try {
            val recovered = executeDeviceSessionRecovery(recovery, post, parse)
            if (recovered != null) {
                result = recovered
                failure = null
            }
        } catch (recoveryError: ApiException) {
            Log.e(
                "PD_AUTH",
                "device-key session recovery failed: ${recoveryError.error} (${recoveryError.message})",
            )
            failure = recoveryError
        }
    }
    return result to failure
}
