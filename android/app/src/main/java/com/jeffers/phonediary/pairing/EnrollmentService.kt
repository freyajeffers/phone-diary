package com.jeffers.phonediary.pairing

import android.content.Context
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.AttestationClient
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.InstallId
import com.jeffers.phonediary.data.PairingAttempt
import com.jeffers.phonediary.data.PairingCancelled
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.RePair
import com.jeffers.phonediary.data.RePairExchange
import com.jeffers.phonediary.data.RePairOutcome
import com.jeffers.phonediary.data.RePairRequest
import com.jeffers.phonediary.data.ScreenScreenshotStore
import com.jeffers.phonediary.data.Session
import com.jeffers.phonediary.data.SplitCustodyStore
import com.jeffers.phonediary.data.encodedPrivateKey
import com.jeffers.phonediary.data.recoverExistingDevice
import com.jeffers.phonediary.data.verifyDeviceIdentity
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.guard.UsageLedger
import com.jeffers.phonediary.push.PushEndpointCleanup
import com.jeffers.phonediary.push.UnifiedPushRegistrar
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.HardwareDeviceKeys
import kotlinx.serialization.json.jsonPrimitive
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
                HardwareDeviceKeys.ensure(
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
     * Reconnects this install to the existing server device named by a parent recovery
     * authorization, without a privileged session.
     *
     * The session used is this phone's own: the stored one when it can still be renewed,
     * otherwise a fresh anonymous account. Nothing here mints, asks for or holds a parent
     * session, and a device has no service-role key to hold.
     *
     * Unlike [pair], this never clears local policy, diary, usage, pause, bonus or receipt
     * state: recovery is continuity, not first-time enrollment. On success only the
     * session and signing key are re-bound, in place, on the same device row
     * ([DeviceStore.applyRecovery]); on any refusal nothing local is touched at all.
     */
    fun recover(
        context: Context,
        code: String,
        nickname: String,
        supabaseUrl: String = BuildConfig.SUPABASE_URL,
        session: Session? = null,
    ): Result<Enrollment> =
        runCatching {
            val store = DeviceStore(context)
            val previous = store.load()
            val api = PhoneDiaryApi(supabaseUrl, BuildConfig.SUPABASE_ANON_KEY)
            // Reuse the session this phone already has when it can still be renewed: a
            // recovery is exactly the case where the server row exists and the local
            // token may not, so a fresh anonymous account is the fallback, not the first
            // choice. Either way it is a device session, never a parent's.
            val signedIn =
                session?.also { api.restoreSession(it) }
                    ?: previous
                        ?.toSession()
                        ?.takeIf { it.missingToken() == null }
                        ?.also { api.restoreSession(it) }
                    ?: api.signInAnonymously()
            // Same rule as pair(): a caller-supplied session is checked before the
            // recovery code is spent.
            signedIn.unusableException()?.let { throw it }
            val hardware =
                HardwareDeviceKeys.ensure(
                    "pd_device_${InstallId.of(context).replace(Regex("[^A-Za-z0-9._-]"), "_")}",
                )
            val saved =
                recoverExistingDevice(
                    api = api,
                    store = store,
                    code = code,
                    nickname = nickname,
                    installId = InstallId.of(context),
                    publicKeyPem = HardwareDeviceKeys.publicKeyPem(hardware.publicKey),
                    keyFingerprint = HardwareDeviceKeys.fingerprint(hardware.publicKey),
                    hardwareKeyAlias = hardware.alias,
                    session = signedIn,
                )
            UnifiedPushRegistrar.registerIfAvailable(context)
            saved
        }

    /**
     * Reconnects this install to the device row it already remembers, after asking the
     * server whether that row is still there.
     *
     * This is the path the setup screen takes when the phone holds an enrollment it can
     * no longer use (a revoked row, a reset one, a session that cannot be renewed) and a
     * parent has issued a new code. It is not `pair()`: that one adopts whatever row the
     * install id names and, if none exists, creates one. Here a row is expected, so the
     * server is asked first ([PhoneDiaryApi.verifyDeviceIdentity]) and:
     *
     *  * a remembered row that still exists (active, revoked or reset) is re-enrolled
     *    against, by the ordinary pairing RPC carrying the same install id. The server
     *    adopts that row and returns its device id, which is asserted rather than
     *    trusted -- a different id means a second row was created and the attempt fails;
     *  * a row the server cannot confirm stops the attempt before any code is spent.
     *    Nothing is enrolled, so no new row can appear beside the old one.
     *
     * The InstallId is never regenerated, and the existing Keystore alias is reused
     * rather than replaced. A successful re-pair keeps every family-scoped store only
     * when the household did not change: the server may reuse this device row under a
     * different family, and then the previous family's queue, policy and custody state
     * are cleared exactly as [pair] does ([shouldClearFamilyStores]).
     *
     * Cancellation is the [attempt] latch, checked between the network steps and refused
     * once the code is about to be spent ([RePair.run]). A cancelled attempt throws
     * [PairingCancelled] and writes nothing -- neither `device.json` nor a family store --
     * because the cleanup below only runs after the server confirmed the binding.
     */
    fun rePair(
        context: Context,
        code: String,
        nickname: String,
        supabaseUrl: String = BuildConfig.SUPABASE_URL,
        session: Session? = null,
        attempt: PairingAttempt = PairingAttempt(),
    ): Result<Enrollment> =
        runCatching {
            val previous =
                DeviceStore(context).load()
                    ?: error("this phone has no enrollment to re-pair")
            val api = PhoneDiaryApi(supabaseUrl, BuildConfig.SUPABASE_ANON_KEY)
            val signedIn = session?.also { api.restoreSession(it) } ?: api.signInAnonymously()
            signedIn.unusableException()?.let { throw it }
            // Network step one is behind us; a cancel from here stops before the code is
            // spent or the hardware key is touched.
            attempt.checkActive()

            val hardware =
                HardwareDeviceKeys.ensure(
                    "pd_device_${InstallId.of(context).replace(Regex("[^A-Za-z0-9._-]"), "_")}",
                )
            val publicPem = HardwareDeviceKeys.publicKeyPem(hardware.publicKey)
            val fingerprint = HardwareDeviceKeys.fingerprint(hardware.publicKey)
            val request =
                RePairRequest(
                    code = code,
                    nickname = nickname,
                    publicKeyPem = publicPem,
                    keyFingerprint = fingerprint,
                    installId = InstallId.of(context),
                    deviceId = previous.deviceId,
                    familyId = previous.familyId,
                )
            val store = DeviceStore(context)
            val exchange =
                RePairExchange(
                    verify = { installId, deviceId, familyId ->
                        api.verifyDeviceIdentity(installId, deviceId, familyId)
                    },
                    enroll = { toSend ->
                        // The attestation is evidence, not a precondition: a phone that cannot
                        // produce one still enrolls, exactly as in pair().
                        api.enrollDevice(
                            pairingCode = toSend.code,
                            nickname = toSend.nickname,
                            publicKeyPem = toSend.publicKeyPem,
                            keyFingerprint = toSend.keyFingerprint,
                            installId = toSend.installId,
                            attestationToken =
                                AttestationEnroller.token(
                                    transport =
                                        BuildConfig.PORTAL_URL
                                            .takeIf { it.isNotBlank() }
                                            ?.let { AttestationClient(it) },
                                    appVersion = BuildConfig.VERSION_NAME,
                                ),
                        )
                    },
                    // The save is the committed region's last step: RePair.run refuses a
                    // cancel once the code has been spent, so this always runs on the
                    // success path.
                    save = { enrollment ->
                        val toStore =
                            enrollment.copy(
                                hardwareKeyAlias = hardware.alias,
                                accessToken = signedIn.accessToken,
                                refreshToken = signedIn.refreshToken,
                                expiresAtEpochSeconds = signedIn.expiresAtEpochSeconds,
                            )
                        // The server may reuse this device row while moving it to the family
                        // named by the code, so the same device id does not guarantee the same
                        // household: run the transfer cleanup whenever the family changed.
                        val previousStored = store.load()
                        if (previousStored != null && shouldClearFamilyStores(previousStored, toStore)) {
                            check(markPendingFamilyClear(context)) { "could not record pending family cleanup" }
                            check(PushEndpointCleanup.prepareForIdentityClear(context, previousStored)) {
                                "could not persist cleanup for the previous push identity"
                            }
                            clearPreviousFamilyStores(context)
                            clearPendingFamilyClear(context)
                        }
                        // Authoritative save: the binding the server just made must replace a
                        // generation a background sync may have written while this was in
                        // flight, and a stale-generation no-op must not read as success.
                        store.replaceEnrollmentAuthoritatively(toStore)
                        UnifiedPushRegistrar.registerIfAvailable(context)
                        toStore
                    },
                )
            when (val outcome = RePair.run(previous, request, exchange, attempt).getOrThrow()) {
                is RePairOutcome.Refused -> {
                    // Recorded so the home screen keeps saying why, then surfaced as the
                    // failure the setup screen shows: nothing was paired and no code spent.
                    DeviceStore(context).markSyncProblem(outcome.problem)
                    throw RefusedRePair(outcome.sentence, verified = outcome.verified)
                }
                is RePairOutcome.Reconnected -> outcome.enrollment
            }
        }

    /**
     * A re-pair the server declined to confirm, as a failure with the sentence to show.
     *
     * It is its own type so the setup screen can tell "the server answered and said no"
     * from a network failure or a refused code -- the first is a fact about this phone,
     * the others are things to retry.
     */
    class RefusedRePair(
        override val message: String,
        val verified: Boolean,
    ) : Exception(message)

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
        clear { ScreenScreenshotStore(context).clear() }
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
