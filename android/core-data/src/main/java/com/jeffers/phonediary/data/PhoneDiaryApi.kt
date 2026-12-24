package com.jeffers.phonediary.data

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.concurrent.CountDownLatch
import javax.net.ssl.HttpsURLConnection

/**
 * The child's whole-diary export window.
 *
 * The phone keeps no portable record of its own first event, so "everything this phone has
 * sent" is asked for from an instant before any event this app can write. The RPC's own
 * defaults (seven days, five thousand rows) are never used: the caller names the window and
 * the ceiling, and the file's manifest is built from the window the server echoes back.
 */
object DiaryExport {
    val ALL_DIARY_START: Instant = Instant.parse("1970-01-01T00:00:00Z")

    /** The RPC's hard ceiling; a larger page would be rejected rather than truncated. */
    const val MAX_LIMIT: Int = 10_000
}

/**
 * A failure the caller can branch on. [error] is the mapped enum; the raw
 * SQLSTATE is kept for logs because it is what the backend teams grep for.
 */
class ApiException(
    val error: ApiError,
    override val message: String,
    val rawCode: String? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

data class Session(
    val accessToken: String,
    val refreshToken: String?,
    val userId: String,
    val expiresAtEpochSeconds: Long,
) {
    /**
     * What is wrong with this session, or null when it is usable and renewable.
     *
     * A session with no refresh token cannot outlive its access token: nothing can renew
     * it, so persisting it is persisting an expiry date. This is the one predicate every
     * path that accepts or stores a session asks, so "usable" cannot drift between them.
     * Whitespace is refused because both tokens travel as a JSON string and then as an
     * `Authorization` header: a value with a line break or a space in it is a truncated
     * or concatenated token, not a valid one.
     */
    fun missingToken(): String? =
        when {
            accessToken.isBlank() -> "missing_access_token"
            accessToken.any(Char::isWhitespace) -> "malformed_access_token"
            refreshToken.isNullOrBlank() -> "missing_refresh_token"
            refreshToken.any(Char::isWhitespace) -> "malformed_refresh_token"
            else -> null
        }

    /**
     * The distinct refusal for a session that cannot be used or renewed, or null when it
     * can. Callers throw this rather than a generic failure, so the reason survives every
     * `runCatching` between here and the screen as [ApiError.AUTH_SESSION_UNUSABLE].
     */
    fun unusableException(): ApiException? =
        missingToken()?.let { missing ->
            ApiException(
                ApiError.AUTH_SESSION_UNUSABLE,
                "the session is unusable ($missing)",
                rawCode = missing,
            )
        }
}

/**
 * An active screen snapshot returned by the child-owned snapshot RPCs.
 *
 * [snapshot] is the structural JSON object exactly as the RPC returned it, and [screenText]
 * is the same bounded text the parent's portal shows. Both mirror the parent-visible
 * payload: the point of these reads is that the child is not shown less than the parent.
 * Nothing here is retained outside the API response, and neither value is allowed anywhere
 * near the PIN-free `CaptureLog` receipt.
 */
data class ScreenSnapshot(
    val eventId: String,
    val observedAt: String,
    val expiresAt: String,
    val packageName: String?,
    val label: String?,
    val snapshot: JsonObject,
    val screenText: String = "",
    val truncated: Boolean = false,
) {
    /** Epoch milliseconds for locale formatting and expiry checks. */
    val observedAtMillis: Long?
        get() = runCatching { Instant.parse(observedAt).toEpochMilli() }.getOrNull()

    val expiresAtMillis: Long?
        get() = runCatching { Instant.parse(expiresAt).toEpochMilli() }.getOrNull()

    val appPackage: String? get() = packageName

    val appLabel: String? get() = label

    /** The structural payload under the name used by the preview canvas. */
    val schematic: JsonObject get() = snapshot

    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val expiry = expiresAtMillis
        return expiry == null || expiry <= nowMillis
    }
}

typealias ScreenSnapshotRecord = ScreenSnapshot

interface PolicyApi {
    fun fetchPolicy(): JsonObject

    fun ackPolicy(
        revision: Int,
        result: String,
        reasonCode: String?,
    ): JsonObject
}

/**
 * The backend client. Deliberately thin: PostgREST and GoTrue over HTTPS with
 * the caller's own token, so RLS and the RPCs decide everything. No service
 * role key exists on a device, and none of these calls bypass the API.
 *
 * `HttpURLConnection` rather than a networking library: this project already
 * depends on BouncyCastle, and adding OkHttp or Ktor for four endpoints would
 * be more supply chain than the job needs. All calls are blocking and must run
 * off the main thread.
 */
class PhoneDiaryApi(
    private val baseUrl: String,
    private val anonKey: String,
    private val timeoutMillis: Int = 15_000,
    /**
     * Whether a plaintext backend may be used at all.
     *
     * Defaults to the process-wide answer the application installs from `BuildConfig.DEBUG`,
     * so a release build refuses `http://` even if a caller forgets to pass anything
     * (R10-NET-01).
     */
    private val allowCleartext: Boolean = DiaryEnvironment.allowCleartext,
) : PolicyApi {
    @Volatile
    var session: Session? = null

    /**
     * Optional hardware-key session recovery callback (`POST /functions/v1/device-session`).
     * Automatically bound by [persistSessionTo] so paired devices silently recover from
     * spent or missing refresh tokens without requiring parent re-pairing.
     */
    @Volatile
    var deviceSessionRecovery: DeviceSessionRecovery? = null

    /**
     * One rotation, shared by every caller that presents the same refresh token.
     *
     * [failure] is the refusal the leader got from the auth endpoint, kept so that a
     * follower is told the same thing the leader was: a rotation that failed because the
     * token family was revoked must not reach the next caller as a generic network retry.
     */
    private class RefreshFlight(
        val refreshToken: String,
        val accessToken: String,
    ) {
        val complete = CountDownLatch(1)

        @Volatile
        var result: Session? = null

        @Volatile
        var failure: ApiException? = null
    }

    private companion object {
        // Refresh well before expiry so a background pause, radio wake-up, or slow TLS
        // handshake cannot turn a still-recoverable session into an expired request.
        internal const val PROACTIVE_REFRESH_LEAD_SECONDS = 15 * 60L

        // GoTrue rotates refresh tokens. Every API instance in this process may have
        // restored the same persisted token, so both the in-flight request and the newest
        // completed session must be shared across instances. The latter closes a race where
        // an instance restored an old enrollment after another instance had already rotated
        // and persisted the token.
        private val refreshFlightsLock = Any()
        private val refreshFlights = mutableMapOf<String, RefreshFlight>()

        // A rotated refresh token is single-use (60 s reuse grace). The session a rotation
        // produced is kept under BOTH the token it replaced (so a late restore of the old
        // enrollment finds the successor) and the token it issued (so the next rotation
        // knows which session it supersedes). Bounded and oldest-first, because the
        // fallback for an evicted entry is a re-read of the disk, never a lost session.
        private const val MAX_REMEMBERED_SESSIONS = 16

        private val latestSessions = LinkedHashMap<String, Session>()

        /** Keeps one session under [key], evicting the oldest entries past the cap. */
        private fun rememberSession(
            key: String,
            value: Session,
        ) {
            latestSessions.remove(key)
            latestSessions[key] = value
            val oldest = latestSessions.keys.iterator()
            while (latestSessions.size > MAX_REMEMBERED_SESSIONS && oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            }
        }
    }

    private val sessionRegistryKey: String
        get() = "$baseUrl\u0000$anonKey"

    /**
     * Called when a refresh replaces the session, so the caller can persist it.
     *
     * Without this the refreshed token lived only in memory: the next process restart
     * restored the old one from disk and the phone was unauthenticated again — which is
     * how a paired phone stopped recording about an hour after pairing, silently.
     */
    var onSessionChanged: ((Session) -> Unit)? = null
        private set

    /**
     * Reattaches a previously persisted session, e.g. after a process restart.
     *
     * A second API instance can be created while the first one is rotating GoTrue's token.
     * Prefer the process-wide newer session when it is for the same refresh-token lineage;
     * otherwise a late restore would resurrect the just-invalidated token.
     */
    fun restoreSession(session: Session) {
        val restored =
            synchronized(refreshFlightsLock) {
                val current = latestSessions[sessionRegistryKey]
                val rotated =
                    session.refreshToken?.let { refresh ->
                        latestSessions["$sessionRegistryKey\u0000$refresh"]
                    }
                when {
                    rotated != null -> rotated
                    current != null &&
                        current.refreshToken == session.refreshToken &&
                        current.expiresAtEpochSeconds >= session.expiresAtEpochSeconds -> current
                    else -> {
                        // A restored session is the newest thing this process knows about
                        // only when it is newer than what it replaces; registering an older
                        // one would make the next 401 rotation present a token GoTrue has
                        // already burned (reuse detection revokes the whole family).
                        if (current == null ||
                            current.refreshToken != session.refreshToken ||
                            session.expiresAtEpochSeconds >= current.expiresAtEpochSeconds
                        ) {
                            rememberSession(sessionRegistryKey, session)
                            session.refreshToken?.let { refresh ->
                                rememberSession("$sessionRegistryKey\u0000$refresh", session)
                            }
                        }
                        latestSessions[sessionRegistryKey] ?: session
                    }
                }
            }
        this.session = restored
        // The caller restored this to make calls with it. A session that cannot be renewed
        // is logged here, in the same breath, rather than an hour later as a bare 401: the
        // callers that can act on it (pairing, the sync worker) check [missingToken]
        // themselves, and the rest still get a line that names the real reason.
        restored.missingToken()?.let { missing ->
            Log.e("PD_AUTH", "restored a session that cannot be renewed ($missing)")
        }
    }
    // -----------------------------------------------------------------------
    // Auth
    // -----------------------------------------------------------------------

    /**
     * Creates an anonymous Supabase user. This is the device's account: it has
     * no email, no password, and no way to sign in anywhere else, which is why
     * deleting the device row is enough to revoke it.
     */
    fun signInAnonymously(): Session {
        val body =
            buildJsonObject {
                put("data", buildJsonObject { })
            }
        val response = request("POST", "/auth/v1/signup", body.toString(), token = null)
        val session =
            parseSession(response) ?: throw ApiException(
                ApiError.UNAUTHENTICATED,
                "anonymous sign-in returned no session (is it enabled in the project?)",
            )
        // The response is 2xx, so the server believes it created a session. If that
        // session cannot be renewed, keeping it would leave a phone that records for an
        // hour and then bounces to setup with no explanation. Fail here instead, with an
        // error of its own, and hand nothing back that could be persisted.
        session.unusableException()?.let { unusable ->
            Log.e(
                "PD_AUTH",
                "anonymous sign-in returned an unusable session (${unusable.rawCode}); refusing to persist it",
            )
            throw unusable
        }
        this.session = session
        return session
    }

    /** Email and password sign-in, used by the portal's siblings and by tests. */
    fun signInWithPassword(
        email: String,
        password: String,
    ): Session {
        val body =
            buildJsonObject {
                put("email", email)
                put("password", password)
            }
        val response = request("POST", "/auth/v1/token?grant_type=password", body.toString(), token = null)
        val session =
            parseSession(response)
                ?: throw ApiException(ApiError.UNAUTHENTICATED, "sign-in returned no session")
        this.session = session
        return session
    }

    private fun parseSession(raw: String): Session? =
        runCatching {
            val obj = Json.parseToJsonElement(raw).jsonObject
            // An explicit null is the same as an absent field: both mean the server did not
            // hand back a token. `content` on JsonNull would be the string "null", which is a
            // token-shaped value that fails only later, at the auth endpoint.
            val access = obj["access_token"]?.jsonPrimitive?.contentOrNull ?: return null
            Session(
                accessToken = access,
                refreshToken = obj["refresh_token"]?.jsonPrimitive?.contentOrNull,
                userId =
                    obj["user"]
                        ?.jsonObject
                        ?.get("id")
                        ?.jsonPrimitive
                        ?.contentOrNull ?: "",
                expiresAtEpochSeconds = obj["expires_at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            )
        }.getOrNull()

    // -----------------------------------------------------------------------
    // RPCs
    // -----------------------------------------------------------------------

    /**
     * The child's own events, for the child's copy of their diary, over an explicit window.
     *
     * The RPC takes its own defaults (the last seven days, five thousand rows) and returns the
     * window it actually used. A caller that let those defaults fill in would export a week
     * while the manifest said "all", so the window and the limit are arguments here, and the
     * result carries the echoed window so the file is labelled with what the server returned
     * rather than with what the caller asked for.
     *
     * @param from inclusive; @param to exclusive, matching `rpc_export_device_events_v1`.
     * @param limit the server's ceiling (1..10000); asking for more is a 400, not a smaller page.
     */
    data class DeviceExport(
        val rows: List<ExportRow>,
        val from: Instant,
        val to: Instant,
        val limit: Int,
    ) {
        /** True when the cap, not the diary, decided how many rows came back. */
        val truncated: Boolean get() = rows.size >= limit
    }

    /**
     * The earliest instant this app can have written an event. The phone keeps no portable
     * record of its own first event, so "this whole diary" starts before any of them; the
     * manifest reports the window the server echoed, not a guess.
     */
    fun exportDeviceEvents(
        from: Instant,
        to: Instant,
        limit: Int = DiaryExport.MAX_LIMIT,
    ): DeviceExport {
        val result =
            rpc(
                "rpc_export_device_events_v1",
                buildJsonObject {
                    put("p_from", from.toString())
                    put("p_to", to.toString())
                    put("p_limit", limit)
                },
            )
        val rows =
            result["rows"]?.jsonArray?.map { element ->
                Json.decodeFromJsonElement(ExportRow.serializer(), element)
            } ?: emptyList()
        return DeviceExport(
            rows = rows,
            from =
                result["from"]
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    ?: from,
            to =
                result["to"]
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    ?: to,
            limit = limit,
        )
    }

    fun enrollDevice(
        pairingCode: String,
        nickname: String,
        publicKeyPem: String,
        keyFingerprint: String,
        installId: String? = null,
        attestationToken: String? = null,
    ): JsonObject =
        rpc(
            "rpc_enroll_device_v1",
            buildJsonObject {
                put("p_code", pairingCode)
                put("p_nickname", nickname)
                put("p_public_key_pem", publicKeyPem)
                put("p_key_fingerprint", keyFingerprint)
                // Optional so an older build still pairs; new builds send it so a second
                // tap adopts this phone's row rather than creating another device.
                if (!installId.isNullOrBlank()) put("p_install_id", installId)
                // Optional for the same reason: a phone that could not attest (an
                // emulator, a vendor without keymaster attestation) still enrolls, and
                // the server records the level as unknown rather than refusing it.
                if (!attestationToken.isNullOrBlank()) {
                    put("p_attestation_token", attestationToken)
                }
            },
        )

    /** Registers exactly one content-free wake endpoint for this device. */
    fun registerPush(
        distributor: String,
        endpoint: String,
        authSecret: String? = null,
        p256dh: String? = null,
        auth: String? = null,
    ): JsonObject =
        rpc(
            "rpc_register_push_v1",
            buildJsonObject {
                put("p_distributor", distributor)
                put("p_endpoint", endpoint)
                authSecret?.let { put("p_auth_secret", it) }
                p256dh?.let { put("p_p256dh", it) }
                auth?.let { put("p_auth", it) }
            },
        )

    /** Removes this device's current wake endpoint; safe to call repeatedly. */
    fun unregisterPush(): JsonObject = rpc("rpc_unregister_push_v1", buildJsonObject {})

    /** Records one append-only consent decision after native state was verified locally. */
    fun recordConsent(
        category: String,
        enabled: Boolean,
        disclosureVersion: Int = 1,
        source: String = "settings",
        nativeState: String? = null,
    ): JsonObject =
        rpc(
            "rpc_record_consent_v1",
            buildJsonObject {
                put("p_category", category)
                put("p_enabled", enabled)
                put("p_disclosure_version", disclosureVersion)
                put("p_source", source)
                if (nativeState != null) put("p_native_state", nativeState)
            },
        )

    /** Latest server-side consent state, returned through an authenticated device RPC. */
    fun currentConsents(): Map<String, Boolean> {
        val result = rpc("rpc_get_device_consents_v1", buildJsonObject { })
        return result
            .mapNotNull { (category, value) ->
                val enabled =
                    value
                        .jsonObject["enabled"]
                        ?.jsonPrimitive
                        ?.content
                        ?.toBooleanStrictOrNull()
                        ?: return@mapNotNull null
                category to enabled
            }.toMap()
    }

    /** Renames this phone. Allowed for the phone itself and for a parent. */
    fun renameDevice(
        deviceId: String,
        nickname: String,
    ): JsonObject =
        rpc(
            "rpc_rename_device_v1",
            buildJsonObject {
                put("p_device", deviceId)
                put("p_nickname", nickname)
            },
        )

    /** One envelope per cycle (§16). The server returns per-collection results. */
    fun sync(envelope: SyncEnvelope): JsonObject {
        val problems = envelope.validate()
        if (problems.isNotEmpty()) {
            throw ApiException(ApiError.PAYLOAD_TOO_LARGE, "envelope rejected locally: ${problems.first().message}")
        }
        val body =
            buildJsonObject {
                put(
                    "p_envelope",
                    SyncJson.parseToJsonElement(
                        SyncJson.encodeToString(SyncEnvelope.serializer(), envelope),
                    ),
                )
            }
        return rpc("rpc_sync_v1", body)
    }

    override fun fetchPolicy(): JsonObject = rpc("rpc_fetch_policy_v1", buildJsonObject { })

    /** Commands queued for this device: pauses, resumes, granted bonus time. */
    fun fetchCommands(): List<JsonObject> {
        val response =
            request(
                "POST",
                "/rest/v1/rpc/rpc_fetch_commands_v1",
                "{}",
                requireSessionToken(),
            )
        val value =
            try {
                Json.parseToJsonElement(response)
            } catch (error: IllegalArgumentException) {
                // SerializationException (malformed JSON) is an IllegalArgumentException.
                throw ApiException(ApiError.UNKNOWN, "fetch commands returned invalid JSON", cause = error)
            }
        return value.jsonArray.mapNotNull { it as? JsonObject }
    }

    fun ackCommand(
        commandId: String,
        state: String,
        rejectionCode: String? = null,
    ): JsonObject =
        rpc(
            "rpc_ack_command_v1",
            buildJsonObject {
                put("p_command", commandId)
                put("p_state", state)
                if (rejectionCode != null) put("p_rejection_code", rejectionCode)
            },
        )

    /**
     * Asks the family for more time on one app. The block screen is the only
     * caller: a child who is told to ask a parent needs something to press.
     */
    fun requestTime(
        packageName: String,
        minutes: Int,
        note: String? = null,
    ): JsonObject =
        rpc(
            "rpc_request_time_v1",
            buildJsonObject {
                put("p_package", packageName)
                put("p_minutes", minutes)
                if (note != null) put("p_note", note)
            },
        )

    /**
     * Reports the device's verdict on a revision: `applied` or `rejected`.
     * The parameter names must match the RPC exactly — `p_result`, not `p_state`.
     */
    override fun ackPolicy(
        revision: Int,
        result: String,
        reasonCode: String?,
    ): JsonObject =
        rpc(
            "rpc_ack_policy_v1",
            buildJsonObject {
                put("p_revision", revision)
                put("p_result", result)
                if (reasonCode != null) put("p_reason_code", reasonCode)
            },
        )

    /**
     * Generic RPC call. Public because the portal and the tests exercise the
     * same surface the app does; there is no privileged path here.
     */
    fun rpc(
        name: String,
        params: JsonObject = JsonObject(emptyMap()),
    ): JsonObject {
        val response = request("POST", "/rest/v1/rpc/$name", params.toString(), requireSessionToken())
        return try {
            Json.parseToJsonElement(response).jsonObject
        } catch (error: IllegalArgumentException) {
            // SerializationException (malformed JSON) is an IllegalArgumentException.
            throw ApiException(ApiError.UNKNOWN, "RPC $name returned invalid JSON", cause = error)
        }
    }

    /**
     * Trades the stored refresh token for a new access token.
     *
     * Supabase access tokens last an hour. Nothing used the refresh token that pairing
     * stored, so every device call turned 401 after that hour and the sync worker
     * classified it as "re-authenticate" — a verdict that only re-pairing can satisfy.
     * The phone looked paired, the portal showed a policy, and the diary simply stopped.
     *
     * Callers do not rotate: GoTrue does, and it does it exactly once. Every caller that
     * presents the same refresh token therefore shares ONE network request (the
     * [RefreshFlight]); a second request with the same token would be reuse detection,
     * which revokes the whole token family. Rotated pairs stay single-use (60 s grace),
     * so both the token that was spent and the token that was issued map to the session
     * that replaced them, and a late restore of an old enrollment is corrected rather
     * than sent back to the server.
     *
     * The rotated pair is adopted before it is published: the access and refresh tokens
     * are stored together through [onSessionChanged] (one `DeviceStore.updateSession`),
     * and a crash before that write leaves the previous, still-valid pair on disk. A
     * refresh answer that is not itself renewable is never adopted.
     *
     * Returns null when there is nothing to refresh with. A refusal from the auth
     * endpoint is thrown as [ApiError.AUTH_REFRESH_FAILED] (or, for an unreadable answer,
     * [ApiError.AUTH_SESSION_INVALID]) rather than returned as null: "the tokens were
     * rejected" and "we could not reach the server" lead to different next steps, and
     * only the first one means the phone has to sign in again.
     */
    fun refreshSession(): Session? {
        val current = session ?: return null
        val refresh = current.refreshToken
        val recovery = deviceSessionRecovery
        if (refresh == null && recovery == null) return null
        val flightKey = refresh ?: "__device_key_recovery__"
        val flight: RefreshFlight
        val leader: Boolean

        synchronized(refreshFlightsLock) {
            val existing = refreshFlights[flightKey]
            if (existing != null) {
                flight = existing
                leader = false
            } else {
                flight = RefreshFlight(flightKey, current.accessToken)
                refreshFlights[flightKey] = flight
                leader = true
            }
        }

        if (!leader) {
            flight.complete.await()
            flight.failure?.let { throw it }
            val result = flight.result ?: return null
            adoptRefreshedSession(flight, result)
            return result
        }

        var result: Session? = null
        var failure: ApiException? = null
        try {
            if (refresh != null) {
                val body = buildJsonObject { put("refresh_token", refresh) }.toString()
                try {
                    val raw = attempt("POST", "/auth/v1/token?grant_type=refresh_token", body, token = null)
                    val renewed = parseSession(raw)
                    if (renewed == null) {
                        failure =
                            ApiException(
                                ApiError.AUTH_SESSION_INVALID,
                                "the refresh answer carried no session",
                            )
                    } else {
                        val merged = renewed.copy(refreshToken = renewed.refreshToken ?: refresh)
                        val unusable = merged.unusableException()
                        if (unusable == null) {
                            result = merged
                            adoptRefreshedSession(flight, merged)
                        } else {
                            Log.e("PD_AUTH", "refresh returned an unusable session; keeping the stored one")
                            failure = unusable
                        }
                    }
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
                    failure = refused
                }
            }

            // Hardware-key fallback (Variant B): when the refresh token is missing or refused
            // by GoTrue, prove identity with the enrolled device key to mint a fresh session.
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
                    val recovered = recoverSessionWithDeviceKey(recovery)
                    if (recovered != null) {
                        result = recovered
                        failure = null
                        adoptRefreshedSession(flight, recovered)
                    }
                } catch (recoveryError: ApiException) {
                    Log.e(
                        "PD_AUTH",
                        "device-key session recovery failed: ${recoveryError.error} (${recoveryError.message})",
                    )
                    failure = recoveryError
                }
            }
        } finally {
            // Publish before releasing waiters. Remove only this flight: a newer flight
            // cannot be allowed to erase it if session restoration raced this request.
            flight.result = result
            flight.failure = failure
            flight.complete.countDown()
            synchronized(refreshFlightsLock) {
                if (refreshFlights[flight.refreshToken] === flight) {
                    refreshFlights.remove(flight.refreshToken)
                }
            }
            // A rotation that produced nothing must not leave its token registered as the
            // newest session, or a later restore would treat a dead lineage as current.
            if (result == null) {
                synchronized(refreshFlightsLock) {
                    latestSessions.remove("$sessionRegistryKey\u0000${flight.refreshToken}")
                }
            }
        }
        // The leader is told what the server said, exactly as a follower is: a refusal is
        // an error with its own value, not a null that reads as "nothing to do".
        failure?.let { throw it }
        return result
    }

    private fun recoverSessionWithDeviceKey(recovery: DeviceSessionRecovery): Session? {
        val body = recovery.buildSignedRequest() ?: return null
        val raw =
            try {
                attempt("POST", "/functions/v1/device-session", body, token = null)
            } catch (e: ApiException) {
                val transport =
                    e.error == ApiError.UNKNOWN ||
                        e.error == ApiError.RATE_LIMITED ||
                        e.error == ApiError.PAYLOAD_TOO_LARGE
                if (transport || e.error == ApiError.FORBIDDEN) throw e
                throw ApiException(
                    ApiError.AUTH_REFRESH_FAILED,
                    "device-session recovery refused: ${e.message}",
                    rawCode = e.rawCode,
                    cause = e,
                )
            }
        val recovered =
            parseSession(raw)
                ?: throw ApiException(
                    ApiError.AUTH_SESSION_INVALID,
                    "the device-session answer carried no session",
                )
        recovered.unusableException()?.let { throw it }
        return recovered
    }

    /**
     * Takes [renewed] as this process's current session and hands the whole pair to the
     * persistence callback in one call.
     *
     * One call, one document, one generation: [DeviceStore.updateSession] writes the
     * access token, the refresh token and the expiry inside a single locked
     * read-modify-write over an atomically renamed file, so no reader can observe a
     * half-rotated pair and a crash leaves either the old pair or the new one.
     */
    private fun adoptRefreshedSession(
        flight: RefreshFlight,
        renewed: Session,
    ) {
        synchronized(refreshFlightsLock) {
            val current = latestSessions[sessionRegistryKey]
            if (current == null ||
                current.refreshToken == flight.refreshToken ||
                renewed.expiresAtEpochSeconds >= current.expiresAtEpochSeconds
            ) {
                rememberSession(sessionRegistryKey, renewed)
                // Both ends of the lineage: the token just spent (a late restore of the old
                // enrollment) and the token just issued (the next rotation's predecessor).
                rememberSession("$sessionRegistryKey\u0000${flight.refreshToken}", renewed)
                renewed.refreshToken?.let { issued ->
                    rememberSession("$sessionRegistryKey\u0000$issued", renewed)
                }
            }
        }
        // A waiting caller from another API instance still needs its local session and
        // persistence callback updated. The access-token check prevents duplicate writes
        // when callers share the same PhoneDiaryApi instance.
        val shouldNotify =
            synchronized(this) {
                val current = session
                val sameLineage =
                    current?.accessToken == flight.accessToken &&
                        (current.refreshToken == flight.refreshToken || current.refreshToken == null)
                if (sameLineage) {
                    session = renewed
                    true
                } else {
                    false
                }
            }
        if (shouldNotify) onSessionChanged?.invoke(renewed)
    }

    fun requireSessionToken(): String {
        val token = session?.accessToken
        return token ?: throw ApiException(ApiError.UNAUTHENTICATED, "no session: sign in first")
    }

    /**
     * Persists refreshed sessions. Call it wherever a stored session is restored:
     * the refresh happens deep in [request], and a token that is not written back is
     * lost at the next process start.
     */
    fun persistSessionTo(store: DeviceStore) {
        onSessionChanged = { s ->
            store.updateSession(s.accessToken, s.refreshToken, s.expiresAtEpochSeconds)
        }
        deviceSessionRecovery = DeviceSessionRecovery { store.buildDeviceSessionRecoveryRequest() }
    }

    // -----------------------------------------------------------------------
    // Transport
    // -----------------------------------------------------------------------

    fun request(
        method: String,
        path: String,
        body: String?,
        token: String?,
    ): String =
        try {
            val effectiveToken =
                if (token != null && !path.startsWith("/auth/")) {
                    // Rotate before the call when the token is inside the lead window, so
                    // the request never races the expiry it is about to hit. A failure is
                    // logged and swallowed on purpose: the request has not been made yet,
                    // so a still-valid token must be allowed to try, and a dead one will
                    // come back as a 401 and take the reactive path below. The session is
                    // never cleared here.
                    val current = session
                    if (current != null && current.refreshToken != null && current.expiresAtEpochSeconds > 0L) {
                        val secondsLeft = current.expiresAtEpochSeconds - System.currentTimeMillis() / 1_000L
                        if (secondsLeft <= PROACTIVE_REFRESH_LEAD_SECONDS) {
                            runCatching { refreshSession() }
                                .onFailure { failure ->
                                    Log.w(
                                        "PD_AUTH",
                                        "the near-expiry refresh did not complete " +
                                            "(${secondsLeft}s left): ${failure.message}",
                                    )
                                }
                        }
                    }
                    session?.accessToken ?: token
                } else {
                    token
                }
            attempt(method, path, body, effectiveToken)
        } catch (e: ApiException) {
            // One retry, only for an expired session, and only when a refresh token exists.
            // A loop here would hammer the auth endpoint on a genuinely revoked device.
            if (e.error == ApiError.UNAUTHENTICATED && (session?.refreshToken != null || deviceSessionRecovery != null)) {
                // Another request may have completed the rotation between this request's
                // 401 and its catch block. Reuse that session instead of rotating again.
                val current = session
                var refreshError: ApiException? = null
                val renewed =
                    if (token != null && current?.accessToken != token) {
                        current
                    } else {
                        try {
                            refreshSession()
                        } catch (failure: ApiException) {
                            refreshError = failure
                            Log.w("PD_AUTH", "the 401 retry could not refresh: ${failure.message}")
                            null
                        }
                    }
                if (renewed != null && renewed.unusableException() == null) {
                    attempt(method, path, body, renewed.accessToken)
                } else {
                    // Preserve retryable transport/rate-limit errors from the refresh attempt so a
                    // transient outage during token rotation does not misclassify as REAUTH_REQUIRED.
                    // Oversized refresh responses are normalized to UNKNOWN so SyncWorker retries
                    // instead of treating them as an oversized sync batch (DROP_AND_REPORT).
                    when (refreshError?.error) {
                        ApiError.UNKNOWN,
                        ApiError.RATE_LIMITED,
                        -> throw refreshError
                        ApiError.PAYLOAD_TOO_LARGE ->
                            throw ApiException(
                                ApiError.UNKNOWN,
                                "the refresh response was oversized: ${refreshError.message}",
                                rawCode = refreshError.rawCode,
                                cause = refreshError,
                            )
                        else -> throw e
                    }
                }
            } else {
                throw e
            }
        }

    private fun attempt(
        method: String,
        path: String,
        body: String?,
        token: String?,
    ): String {
        // Refused before a socket is opened: a release build pointed at an http:// backend
        // must not send one request (R10-NET-01).
        TransportSecurity.refuseReason(baseUrl, allowCleartext)?.let { reason ->
            throw ApiException(ApiError.UNKNOWN, reason)
        }
        val target = URL(baseUrl.trimEnd('/') + path)
        val connection = openHttpConnection(target)
        connection.apply {
            requestMethod = method
            connectTimeout = timeoutMillis
            readTimeout = timeoutMillis
            doOutput = body != null
            // A redirect is not followed: an update-sized response from somewhere else is
            // how a captive portal, or a compromised mirror, answers instead of the server
            // that was asked.
            instanceFollowRedirects = false
            setRequestProperty("apikey", anonKey)
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }

        try {
            body?.let { payload ->
                connection.outputStream.use { it.write(payload.toByteArray()) }
            }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            // The body is read under the transport rules, which refuse a redirect, either kind
            // of oversized answer and a `200 OK` that is not JSON at all (R10-NET-01).
            val text =
                readResponseBody(
                    status = status,
                    declaredLength = connection.contentLengthLong,
                    contentType = connection.contentType,
                    stream = stream,
                )

            if (status !in 200..299) {
                throw errorFrom(path, status, text)
            }
            return text
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            // Network failure is not an API verdict: the caller should retry.
            throw ApiException(ApiError.UNKNOWN, "network error: ${e.message}", cause = e)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * PostgREST returns `code` as the SQLSTATE, which is how the server
     * distinguishes a stale revision from a rate limit. Branching on the message
     * would break the moment someone rewords it.
     */
    private fun errorFrom(
        path: String,
        status: Int,
        raw: String,
    ): ApiException {
        val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        val code =
            obj?.get("error_code")?.jsonPrimitive?.content
                ?: obj?.get("code")?.jsonPrimitive?.content
        val message =
            obj?.get("message")?.jsonPrimitive?.content
                ?: obj?.get("error_description")?.jsonPrimitive?.content
                ?: obj?.get("msg")?.jsonPrimitive?.content
                ?: "HTTP $status"

        val mapped =
            ApiError.fromCode(code).takeIf { it != ApiError.UNKNOWN }
                ?: when (status) {
                    400 -> ApiError.VALIDATION_FAILED
                    401 -> ApiError.UNAUTHENTICATED
                    403 -> ApiError.FORBIDDEN
                    404 -> ApiError.NOT_FOUND
                    409 -> ApiError.CONFLICT_STATE
                    413 -> ApiError.PAYLOAD_TOO_LARGE
                    422 ->
                        if (path.startsWith("/auth/")) {
                            ApiError.UNAUTHENTICATED
                        } else {
                            ApiError.POLICY_INVALID
                        }
                    429 -> ApiError.RATE_LIMITED
                    else -> ApiError.UNKNOWN
                }

        return ApiException(mapped, message, code)
    }
}

/**
 * Consumes one parent-issued recovery code with this install's own identity.
 *
 * The session is this phone's ordinary anonymous device account: nothing here mints,
 * asks for, or carries a parent session, and there is no service-role key on a device
 * to use. The server (docs/specs/device-recovery-rpc-contract.md §3) matches the
 * presented `install_id` against the exact device the code was issued for and refuses
 * cross-family or ambiguous adoption; on success it re-binds only the session and key.
 *
 * Unlike [PhoneDiaryApi.enrollDevice] this does not raise for an unusable code: v2
 * answers `{ok:false, code, reason}` so the refusal can be audited, and the result is
 * the typed [RecoveryOutcome] the screen switches on.
 *
 * Top-level like [myScreenSnapshots], so the client class stays within its function
 * budget: this is one RPC and its decoding, not a new responsibility of the transport.
 */
fun PhoneDiaryApi.consumeDeviceRecovery(
    code: String,
    nickname: String,
    publicKeyPem: String,
    keyFingerprint: String,
    installId: String,
): RecoveryOutcome {
    val result =
        rpc(
            "rpc_consume_device_recovery_v2",
            buildJsonObject {
                put("p_code", code)
                put("p_nickname", nickname)
                put("p_public_key_pem", publicKeyPem)
                put("p_key_fingerprint", keyFingerprint)
                put("p_install_id", installId)
            },
        )
    return RecoveryBinding.from(result)?.let { RecoveryOutcome.Recovered(it) }
        ?: RecoveryOutcome.Refused(RecoveryRefusal.from(result))
}

/**
 * Asks whether the device this phone remembers still exists, before any re-pair.
 *
 * The one question a phone with a dead session could not ask: `current_device_id()`
 * answers nothing once a row is revoked, so every other device RPC is a `PT403` that
 * cannot say why. This one is callable with any authenticated session (a fresh
 * anonymous one included) and answers about [deviceId] only when [installId] matches
 * it too. It is read-only: it adopts nothing and writes no device row.
 *
 * An extension rather than a member so the growing device call surface stays a set of
 * named files instead of one class.
 *
 * @return the server's verdict, with no row named when it could not match the pair.
 */
fun PhoneDiaryApi.verifyDeviceIdentity(
    installId: String,
    deviceId: String,
    familyId: String? = null,
): DeviceIdentity =
    DeviceIdentity.from(
        rpc(
            "rpc_verify_device_identity_v1",
            buildJsonObject {
                put("p_install_id", installId)
                put("p_device_id", deviceId)
                if (!familyId.isNullOrBlank()) put("p_family_id", familyId)
            },
        ),
    )

/** Lists active snapshots selected by the authenticated device session. */
fun PhoneDiaryApi.myScreenSnapshots(limit: Int = 30): List<ScreenSnapshot> {
    require(limit > 0) { "limit must be positive" }
    val response =
        request(
            "POST",
            "/rest/v1/rpc/rpc_my_screen_snapshots_v1",
            buildJsonObject { put("p_limit", limit) }.toString(),
            requireSessionToken(),
        )
    val value = parseScreenSnapshotJson(response)
    if (value is JsonNull) return emptyList()
    val rows =
        runCatching { value.jsonArray }.getOrElse {
            throw ApiException(ApiError.UNKNOWN, "screen snapshot list returned invalid JSON", cause = it)
        }
    return rows.map(::decodeScreenSnapshot)
}

/** Reads one active snapshot selected by the authenticated device session. */
fun PhoneDiaryApi.myScreenSnapshot(eventId: String): ScreenSnapshot? {
    require(eventId.isNotBlank()) { "eventId must not be blank" }
    val response =
        request(
            "POST",
            "/rest/v1/rpc/rpc_my_screen_snapshot_v1",
            buildJsonObject { put("p_event", eventId) }.toString(),
            requireSessionToken(),
        )
    val value = parseScreenSnapshotJson(response)
    if (value is JsonNull) return null
    return decodeScreenSnapshot(value)
}

private fun parseScreenSnapshotJson(response: String): JsonElement =
    runCatching { Json.parseToJsonElement(response) }.getOrElse {
        throw ApiException(ApiError.UNKNOWN, "screen snapshot RPC returned invalid JSON", cause = it)
    }

private fun decodeScreenSnapshot(element: JsonElement): ScreenSnapshot {
    val obj =
        runCatching { element.jsonObject }.getOrElse {
            throw ApiException(ApiError.UNKNOWN, "screen snapshot RPC returned an invalid row", cause = it)
        }
    return runCatching {
        val structural = obj["snapshot"]?.jsonObject ?: throw IllegalArgumentException("missing snapshot payload")
        ScreenSnapshot(
            eventId = obj.requiredSnapshotString("event_id"),
            observedAt = obj.requiredSnapshotString("observed_at"),
            expiresAt = obj.requiredSnapshotString("expires_at"),
            packageName = obj.optionalSnapshotString("package"),
            label = obj.optionalSnapshotString("label"),
            snapshot = structural,
            // The server bounds this at 2 KB; a blank value is the RPC's own "nothing captured".
            screenText = obj.optionalSnapshotString("screen_text").orEmpty(),
            truncated = obj["truncated"]?.jsonPrimitive?.content == "true",
        )
    }.getOrElse {
        throw ApiException(ApiError.UNKNOWN, "screen snapshot RPC returned an incomplete row", cause = it)
    }
}

private fun JsonObject.requiredSnapshotString(name: String): String =
    this[name]?.jsonPrimitive?.content
        ?: throw IllegalArgumentException("missing $name")

/**
 * Opens [target] as an HTTP connection, refusing a backend that hands back anything
 * else, or plain HTTP where HTTPS was asked for.
 */
private fun openHttpConnection(target: URL): HttpURLConnection {
    val connection =
        (target.openConnection() as? HttpURLConnection)
            ?: throw ApiException(ApiError.UNKNOWN, "backend did not provide an HTTP connection")
    if (target.protocol.equals("https", ignoreCase = true) && connection !is HttpsURLConnection) {
        throw ApiException(ApiError.UNKNOWN, "HTTPS backend did not provide an HttpsURLConnection")
    }
    return connection
}

private fun JsonObject.optionalSnapshotString(name: String): String? {
    val value = this[name]?.jsonPrimitive?.contentOrNull
    return value
}
