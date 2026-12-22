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

    private class RefreshFlight(
        val refreshToken: String,
        val accessToken: String,
    ) {
        val complete = CountDownLatch(1)

        @Volatile
        var result: Session? = null
    }

    private companion object {
        // Refresh well before expiry so a background pause, radio wake-up, or slow TLS
        // handshake cannot turn a still-recoverable session into an expired request.
        private const val PROACTIVE_REFRESH_LEAD_SECONDS = 15 * 60L

        // GoTrue rotates refresh tokens. Every API instance in this process may have
        // restored the same persisted token, so both the in-flight request and the newest
        // completed session must be shared across instances. The latter closes a race where
        // an instance restored an old enrollment after another instance had already rotated
        // and persisted the token.
        private val refreshFlightsLock = Any()
        private val refreshFlights = mutableMapOf<String, RefreshFlight>()
        private val latestSessions = mutableMapOf<String, Session>()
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
                        latestSessions[sessionRegistryKey] = session
                        session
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
     * GoTrue rotates refresh tokens. Calls from overlapping workers or API instances must
     * therefore share one network request; otherwise the first response invalidates the
     * token the second request is still trying to rotate.
     *
     * Returns null when there is nothing to refresh with, or when the server refuses;
     * the caller then keeps the honest REAUTH_REQUIRED verdict.
     */
    fun refreshSession(): Session? {
        val current = session ?: return null
        val refresh = current.refreshToken ?: return null
        val flight: RefreshFlight
        val leader: Boolean

        synchronized(refreshFlightsLock) {
            val existing = refreshFlights[refresh]
            if (existing != null) {
                flight = existing
                leader = false
            } else {
                flight = RefreshFlight(refresh, current.accessToken)
                refreshFlights[refresh] = flight
                leader = true
            }
        }

        if (!leader) {
            flight.complete.await()
            val result = flight.result
            if (result != null) adoptRefreshedSession(flight, result)
            return result
        }

        var result: Session? = null
        try {
            val body = buildJsonObject { put("refresh_token", flight.refreshToken) }.toString()
            val raw =
                runCatching {
                    attempt("POST", "/auth/v1/token?grant_type=refresh_token", body, token = null)
                }.getOrNull()
            val renewed = raw?.let(::parseSession)
            if (renewed != null) {
                // A refresh answer may omit the refresh token; dropping the old one would
                // make the *next* expiry unrecoverable.
                val merged = renewed.copy(refreshToken = renewed.refreshToken ?: flight.refreshToken)
                // A merged answer that is still unusable (a blank or malformed token in the
                // response, or an answer with no access token) must not replace the session
                // that is on disk: adopting it would trade a working token for a dead one.
                if (merged.unusableException() == null) {
                    result = merged
                    adoptRefreshedSession(flight, merged)
                } else {
                    Log.e("PD_AUTH", "refresh returned an unusable session; keeping the stored one")
                }
            }
            return result
        } finally {
            // Publish before releasing waiters. Remove only this flight: a newer flight
            // cannot be allowed to erase it if session restoration raced this request.
            flight.result = result
            flight.complete.countDown()
            synchronized(refreshFlightsLock) {
                if (refreshFlights[flight.refreshToken] === flight) {
                    refreshFlights.remove(flight.refreshToken)
                }
            }
        }
    }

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
                latestSessions[sessionRegistryKey] = renewed
                latestSessions["$sessionRegistryKey\u0000${flight.refreshToken}"] = renewed
            }
        }
        // A waiting caller from another API instance still needs its local session and
        // persistence callback updated. The access-token check prevents duplicate writes
        // when callers share the same PhoneDiaryApi instance.
        val shouldNotify =
            synchronized(this) {
                val current = session
                if (current?.accessToken == flight.accessToken && current.refreshToken == flight.refreshToken) {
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
                    val current = session
                    if (current != null &&
                        current.expiresAtEpochSeconds > 0L &&
                        current.expiresAtEpochSeconds - System.currentTimeMillis() / 1_000L <=
                        PROACTIVE_REFRESH_LEAD_SECONDS
                    ) {
                        refreshSession()
                    }
                    session?.accessToken ?: token
                } else {
                    token
                }
            attempt(method, path, body, effectiveToken)
        } catch (e: ApiException) {
            // One retry, only for an expired session, and only when a refresh token exists.
            // A loop here would hammer the auth endpoint on a genuinely revoked device.
            if (e.error == ApiError.UNAUTHENTICATED && session?.refreshToken != null) {
                // Another request may have completed the rotation between this request's
                // 401 and its catch block. Reuse that session instead of rotating again.
                val current = session
                val renewed =
                    if (token != null && current?.accessToken != token) {
                        current
                    } else {
                        refreshSession()
                    }
                if (renewed != null && renewed.unusableException() == null) {
                    attempt(method, path, body, renewed.accessToken)
                } else {
                    // Nothing renewable came back. The original refusal stands, unchanged:
                    // a broken sign-in must not be relabelled as a network failure here.
                    throw e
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
