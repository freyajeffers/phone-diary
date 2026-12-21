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
import com.jeffers.phonediary.data.SplitCustodyStore
import com.jeffers.phonediary.data.encodedPrivateKey
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.guard.UsageLedger
import com.jeffers.phonediary.push.PushEndpointCleanup
import com.jeffers.phonediary.push.UnifiedPushRegistrar
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.HardwareDeviceKeys
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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
            if (previous != null && hasPendingFamilyClear(context)) {
                clearPreviousFamilyStores(context)
                clearPendingFamilyClear(context)
            }
            val api = PhoneDiaryApi(supabaseUrl, BuildConfig.SUPABASE_ANON_KEY)
            val signedIn = session?.also { api.restoreSession(it) } ?: api.signInAnonymously()
            // A session handed in by a caller is not re-checked by the sign-in above, and
            // the next step spends the pairing code. Refuse an unusable one here, before
            // the server consumes anything, rather than at the save afterwards.
            signedIn.unusableException()?.let { throw it }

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

            // Clear the old household before making the new enrollment durable. Custody is
            // stored in SQLCipher and can fail independently; if it does, the old enrollment
            // remains the active one and the pairing returns an error instead of leaving a
            // new enrollment alongside old-family custody.
            if (previous != null && shouldClearFamilyStores(previous, enrollment)) {
                check(markPendingFamilyClear(context)) { "could not record pending family cleanup" }
                check(PushEndpointCleanup.prepareForIdentityClear(context, previous)) {
                    "could not persist cleanup for the previous push identity"
                }
                clearPreviousFamilyStores(context)
            }

            DeviceStore(context).savePaired(enrollment)
            clearPendingFamilyClear(context)

            // Registration is optional and now has a durable, already-cleaned enrollment
            // to authenticate with. It runs after the wipe because a push wake-up starts a
            // sync immediately, and that pass must not find the previous family's queue.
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
            // Same rule as pair(): a caller-supplied session is checked before the
            // recovery code is spent.
            signedIn.unusableException()?.let { throw it }
            val hardware =
                HardwareDeviceKeys.create(
                    "pd_device_${InstallId.of(context).replace(Regex("[^A-Za-z0-9._-]"), "_")}",
                )
            val publicPem = HardwareDeviceKeys.publicKeyPem(hardware.publicKey)
            val fingerprint = HardwareDeviceKeys.fingerprint(hardware.publicKey)
            val result =
                api.rpc(
                    "rpc_consume_device_recovery_v2",
                    buildJsonObject {
                        put("p_code", code)
                        put("p_nickname", nickname)
                        put("p_public_key_pem", publicPem)
                        put("p_key_fingerprint", fingerprint)
                        put("p_install_id", InstallId.of(context))
                    },
                )
            // v2 answers a refusal with {ok:false, code, reason} instead of raising, so
            // the reason survives the HTTP layer. It is carried as the failure's message
            // because the server's audit entry is the durable record; the screen shows
            // the reason and never clears anything on a refusal.
            if (result["ok"]?.jsonPrimitive?.contentOrNull == "false") {
                error(
                    result["reason"]?.jsonPrimitive?.contentOrNull
                        ?: result["code"]?.jsonPrimitive?.contentOrNull
                        ?: "recovery refused",
                )
            }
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
            DeviceStore(context).savePaired(enrollment)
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

    private const val PREFERENCES = "pairing_recovery"
    private const val PENDING_FAMILY_CLEAR = "pending_family_clear"

    private fun hasPendingFamilyClear(context: Context): Boolean =
        context
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(PENDING_FAMILY_CLEAR, false)

    private fun markPendingFamilyClear(context: Context): Boolean =
        context
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PENDING_FAMILY_CLEAR, true)
            .commit()

    private fun clearPendingFamilyClear(context: Context) {
        context
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .remove(PENDING_FAMILY_CLEAR)
            .commit()
    }

    private fun clearPreviousFamilyStores(context: Context) {
        var firstFailure: Throwable? = null

        fun clear(block: () -> Unit) {
            runCatching(block).onFailure { failure ->
                if (firstFailure == null) firstFailure = failure else firstFailure.addSuppressed(failure)
            }
        }

        // Attempt every store even when one is unavailable, so a partial failure cannot leave
        // unrelated old-family state behind while pairing is already being rejected.
        clear { SplitCustodyStore(context).clearCustody() }
        clear { PolicyStore(context).clear() }
        clear { BonusStore(context).clear() }
        clear { UsageLedger(context).clear() }
        clear { PauseStore(context).clear() }
        clear { EventStore(context).clear() }
        clear { CaptureLog.forContext(context).clear() }

        firstFailure?.let { throw IllegalStateException("could not clear previous family state", it) }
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
