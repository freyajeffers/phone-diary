package com.jeffers.phonediary.pairing

import android.content.Context
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.AttestationClient
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.InstallId
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.Session
import com.jeffers.phonediary.data.encodedPrivateKey
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.guard.UsageLedger
import com.jeffers.phonediary.push.UnifiedPushRegistrar
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.HardwareDeviceKeys
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.spec.PKCS8EncodedKeySpec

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
     *
     * `session` is for a caller that already has an account in hand: the zero-touch
     * worker redeems the QR's token with an anonymous session, and the token is bound to
     * *that* account, so signing in a second time would enroll the family's phone under a
     * different account than the one the audit row names. `supabaseUrl` is the backend the
     * QR named, which is the portal's own project rather than whatever this APK was built
     * against.
     */
    fun pair(
        context: Context,
        code: String,
        nickname: String,
        supabaseUrl: String = BuildConfig.SUPABASE_URL,
        session: Session? = null,
    ): Result<Enrollment> =
        runCatching {
            val previous = DeviceStore(context).load()
            val api = PhoneDiaryApi(supabaseUrl, BuildConfig.SUPABASE_ANON_KEY)
            val signedIn = session?.also { api.restoreSession(it) } ?: api.signInAnonymously()

            val hardware =
                HardwareDeviceKeys.create(
                    "pd_device_${InstallId.of(context).replace(Regex("[^A-Za-z0-9._-]"), "_")}",
                )
            val publicPem = HardwareDeviceKeys.publicKeyPem(hardware.publicKey)
            val fingerprint = HardwareDeviceKeys.fingerprint(hardware.publicKey)

            // Attestation is evidence, not a precondition: a phone that cannot produce a
            // chain (an emulator, a vendor without keymaster attestation, no portal URL in
            // this build) enrolls anyway and the server records `unknown`.
            val attestationToken =
                AttestationEnroller.token(
                    transport =
                        BuildConfig.PORTAL_URL
                            .takeIf { it.isNotBlank() }
                            ?.let { AttestationClient(it) },
                    appVersion = BuildConfig.VERSION_NAME,
                )

            val result =
                api.enrollDevice(
                    pairingCode = code,
                    nickname = nickname,
                    publicKeyPem = publicPem,
                    keyFingerprint = fingerprint,
                    // Makes pairing idempotent for this installation: a second tap adopts the
                    // existing device row instead of adding another phone to the family.
                    installId = InstallId.of(context),
                    attestationToken = attestationToken,
                )

            val returnedDeviceId =
                result["device_id"]?.jsonPrimitive?.content
                    ?: error("server returned no device_id")
            val reused = result["reused"]?.jsonPrimitive?.content?.toBoolean() ?: false
            if (previous != null && (returnedDeviceId != previous.deviceId || !reused)) {
                error("server did not reuse this installation's device")
            }

            val enrollment =
                Enrollment(
                    deviceId = returnedDeviceId,
                    familyId = result["family_id"]?.jsonPrimitive?.content ?: "",
                    familyName = result["family_name"]?.jsonPrimitive?.content ?: "",
                    deviceName = nickname,
                    keyFingerprint = fingerprint,
                    publicKeyPem = publicPem,
                    hardwareKeyAlias = hardware.alias,
                    // The private key never touches storage in the clear: it is wrapped
                    // by a non-exportable Keystore key before the file is written.
                    wrappedPrivateKey =
                        "",
                    accessToken = signedIn.accessToken,
                    refreshToken = signedIn.refreshToken,
                    expiresAtEpochSeconds = signedIn.expiresAtEpochSeconds,
                )

            DeviceStore(context).save(enrollment)

            // Pairing binds this phone to a (possibly different) account, so any policy,
            // granted bonus, usage ledger, pause, queued event, or capture receipt left
            // from a previous enrollment belongs to someone else. Leaving them would make
            // the new device trust an old policy — and refuse its own revision 1 as "not
            // newer than revision 6" — keep an app blocked because a stranger paused it,
            // or upload one family's diary into another family's page.
            //
            // After the save, never before: a pairing that fails part-way must leave the
            // previous enrollment whole, the same rule the v0.5.3 Keystore migration
            // follows when wrapping the private key temporarily throws.
            if (shouldClearFamilyStores(previous, enrollment)) {
                PolicyStore(context).clear()
                BonusStore(context).clear()
                UsageLedger(context).clear()
                PauseStore(context).clear()
                EventStore(context).clear()
                CaptureLog.forContext(context).clear()
            }

            // Registration is optional and now has a durable, already-cleaned enrollment
            // to authenticate with. It runs after the wipe because a push wake-up starts
            // a sync immediately, and that pass must not find the previous family's queue.
            UnifiedPushRegistrar.registerIfAvailable(context)

            enrollment
        }

    /**
     * Reconnects a reinstall to the existing server device named by a parent recovery
     * authorization. Unlike pair(), this never clears local policy, diary, usage, pause,
     * bonus or receipt state: recovery is continuity, not first-time enrollment.
     */
    fun recover(
        context: Context,
        code: String,
        nickname: String,
        supabaseUrl: String = BuildConfig.SUPABASE_URL,
        session: Session? = null,
    ): Result<Enrollment> =
        runCatching {
            val api = PhoneDiaryApi(supabaseUrl, BuildConfig.SUPABASE_ANON_KEY)
            val signedIn = session?.also { api.restoreSession(it) } ?: api.signInAnonymously()
            val hardware =
                HardwareDeviceKeys.create(
                    "pd_device_${InstallId.of(context).replace(Regex("[^A-Za-z0-9._-]"), "_")}",
                )
            val publicPem = HardwareDeviceKeys.publicKeyPem(hardware.publicKey)
            val fingerprint = HardwareDeviceKeys.fingerprint(hardware.publicKey)
            val result =
                api.rpc(
                    "rpc_consume_device_recovery_v1",
                    buildJsonObject {
                        put("p_code", code)
                        put("p_nickname", nickname)
                        put("p_public_key_pem", publicPem)
                        put("p_key_fingerprint", fingerprint)
                        put("p_install_id", InstallId.of(context))
                    },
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
                    hardwareKeyAlias = hardware.alias,
                    wrappedPrivateKey =
                        "",
                    accessToken = signedIn.accessToken,
                    refreshToken = signedIn.refreshToken,
                    expiresAtEpochSeconds = signedIn.expiresAtEpochSeconds,
                )
            DeviceStore(context).save(enrollment)
            UnifiedPushRegistrar.registerIfAvailable(context)
            enrollment
        }

    /**
     * Rebuilds the signing key for later use (event-batch signatures), unwrapping
     * it from the Keystore-protected blob.
     */
    fun privateKeyOf(enrollment: Enrollment): java.security.PrivateKey {
        val encoded = enrollment.encodedPrivateKey() ?: error("enrollment carries no private key")
        return Ed25519.keyFactory().generatePrivate(PKCS8EncodedKeySpec(encoded))
    }

    /**
     * Family-scoped stores survive only a same-device, same-family recovery pairing. Any transfer
     * to a different device or different household must wipe the previous household's state.
     */
    internal fun shouldClearFamilyStores(
        previous: Enrollment?,
        incoming: Enrollment,
    ): Boolean =
        previous == null ||
            previous.deviceId != incoming.deviceId ||
            previous.familyId != incoming.familyId
}
