package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.security.DeviceKeys
import com.jeffers.phonediary.security.Ed25519
import kotlinx.serialization.json.jsonPrimitive
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * The one place that performs enrollment, shared by the onboarding screen and
 * the debug entry point, so device testing exercises the same code the user
 * would.
 */
object EnrollmentService {

    /**
     * Creates this device's anonymous account, generates its keypair, and binds
     * both to the family whose pairing code was typed.
     *
     * Nothing is persisted until enrollment succeeds, so a failed pairing
     * leaves no half-state behind: no orphaned account, no key with no device.
     */
    fun pair(context: Context, code: String, nickname: String): Result<Enrollment> = runCatching {
        val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
        val session = api.signInAnonymously()

        val keys = DeviceKeys.generate()
        val publicPem = DeviceKeys.publicKeyPem(keys)
        val fingerprint = DeviceKeys.fingerprint(keys)

        val result = api.enrollDevice(
            pairingCode = code,
            nickname = nickname,
            publicKeyPem = publicPem,
            keyFingerprint = fingerprint,
        )

        val enrollment = Enrollment(
            deviceId = result["device_id"]?.jsonPrimitive?.content
                ?: error("server returned no device_id"),
            familyId = result["family_id"]?.jsonPrimitive?.content ?: "",
            keyFingerprint = fingerprint,
            publicKeyPem = publicPem,
            privateKeyPkcs8Base64 = Base64.getEncoder().encodeToString(keys.private.encoded),
            accessToken = session.accessToken,
            refreshToken = session.refreshToken,
            expiresAtEpochSeconds = session.expiresAtEpochSeconds,
        )

        DeviceStore(context).save(enrollment)
        enrollment
    }

    /** Rebuilds the signing key for later use (event-batch signatures). */
    fun privateKeyOf(enrollment: Enrollment): java.security.PrivateKey =
        Ed25519.keyFactory()
            .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(enrollment.privateKeyPkcs8Base64)))
}
