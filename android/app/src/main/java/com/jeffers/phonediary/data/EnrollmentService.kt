package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.UsageLedger
import com.jeffers.phonediary.push.UnifiedPushRegistrar
import com.jeffers.phonediary.security.DeviceKeyVault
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
    fun pair(
        context: Context,
        code: String,
        nickname: String,
    ): Result<Enrollment> =
        runCatching {
            val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
            val session = api.signInAnonymously()

            val keys = DeviceKeys.generate()
            val publicPem = DeviceKeys.publicKeyPem(keys)
            val fingerprint = DeviceKeys.fingerprint(keys)

            val result =
                api.enrollDevice(
                    pairingCode = code,
                    nickname = nickname,
                    publicKeyPem = publicPem,
                    keyFingerprint = fingerprint,
                    // Makes pairing idempotent for this installation: a second tap adopts the
                    // existing device row instead of adding another phone to the family.
                    installId = InstallId.of(context),
                )

            val enrollment =
                Enrollment(
                    deviceId =
                        result["device_id"]?.jsonPrimitive?.content
                            ?: error("server returned no device_id"),
                    familyId = result["family_id"]?.jsonPrimitive?.content ?: "",
                    familyName = result["family_name"]?.jsonPrimitive?.content ?: "",
                    deviceName = nickname,
                    keyFingerprint = fingerprint,
                    publicKeyPem = publicPem,
                    // The private key never touches storage in the clear: it is wrapped
                    // by a non-exportable Keystore key before the file is written.
                    wrappedPrivateKey = DeviceKeyVault.wrap(keys.private.encoded),
                    accessToken = session.accessToken,
                    refreshToken = session.refreshToken,
                    expiresAtEpochSeconds = session.expiresAtEpochSeconds,
                )

            DeviceStore(context).save(enrollment)
            // Registration is optional and now has a durable enrollment to authenticate with.
            UnifiedPushRegistrar.registerIfAvailable(context)

            // Pairing binds this phone to a (possibly different) account, so any
            // policy, granted bonus, or usage ledger left from a previous
            // enrollment belongs to someone else. Leaving them would make the new
            // device trust an old policy — and refuse its own revision 1 as "not
            // newer than revision 6".
            PolicyStore(context).clear()
            BonusStore(context).clear()
            UsageLedger(context).clear()

            enrollment
        }

    /**
     * Rebuilds the signing key for later use (event-batch signatures), unwrapping
     * it from the Keystore-protected blob.
     */
    fun privateKeyOf(enrollment: Enrollment): java.security.PrivateKey {
        val encoded =
            when {
                enrollment.wrappedPrivateKey.isNotBlank() -> DeviceKeyVault.unwrap(enrollment.wrappedPrivateKey)
                enrollment.privateKeyPkcs8Base64 != null ->
                    Base64.getDecoder().decode(enrollment.privateKeyPkcs8Base64)
                else -> error("enrollment carries no private key")
            }
        return Ed25519.keyFactory().generatePrivate(PKCS8EncodedKeySpec(encoded))
    }
}
