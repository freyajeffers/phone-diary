package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/** A challenge the portal minted, and the token that proves it came from there. */
data class AttestationChallenge(
    val base64Url: String,
    val token: String,
    val expiresAt: String?,
) {
    /** The raw bytes the attestation key must be created with. */
    fun bytes(): ByteArray? =
        runCatching { Base64.getUrlDecoder().decode(base64Url) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
}

/**
 * The transport half of key attestation: two JSON calls to the portal host (§19.3).
 *
 * It is a separate interface because the portal is reachable during enrollment and nowhere
 * else — sync never touches it — and because a phone that cannot reach it must still be
 * able to pair. Every method answers `null` rather than throwing: the caller enrolls
 * unattested, and the reason is logged rather than shown to a parent.
 *
 * `HttpURLConnection` for the same reason [PhoneDiaryApi] uses it: one JSON POST twice in
 * a device's lifetime does not justify a networking dependency.
 */
interface AttestationTransport {
    /** `POST /attest/challenge`. */
    fun challenge(): AttestationChallenge?

    /** `POST /attest`; returns the short-lived verdict token, or null when refused. */
    fun verify(
        challengeToken: String,
        chainPem: List<String>,
        appVersion: String,
    ): String?
}

class AttestationClient(
    private val baseUrl: String,
    private val timeoutMillis: Int = 10_000,
) : AttestationTransport {
    private val json = Json { ignoreUnknownKeys = true }

    override fun challenge(): AttestationChallenge? {
        val body = post("/attest/challenge", buildJsonObject { }) ?: return null
        val challenge = body["challenge"]?.jsonPrimitive?.content ?: return null
        val token = body["challenge_token"]?.jsonPrimitive?.content ?: return null
        return AttestationChallenge(
            base64Url = challenge,
            token = token,
            expiresAt = body["expires_at"]?.jsonPrimitive?.content,
        )
    }

    override fun verify(
        challengeToken: String,
        chainPem: List<String>,
        appVersion: String,
    ): String? {
        val payload =
            buildJsonObject {
                put("challenge_token", challengeToken)
                put("app_version", appVersion)
                put("chain", JsonArray(chainPem.map(::JsonPrimitive)))
            }
        // A token exists only when the server accepted the chain; a refusal is a 422 with
        // reasons, which is an answer to record rather than an error to surface.
        return post("/attest", payload)?.get("token")?.jsonPrimitive?.content
    }

    private fun post(
        path: String,
        payload: JsonObject,
    ): JsonObject? {
        if (baseUrl.isBlank()) return null

        var connection: HttpURLConnection? = null
        return try {
            connection = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
            // The portal base is configured, not pinned by this class, and a redirect would
            // move the attestation POST (which carries the certificate chain) to a host this
            // build never named. A 3xx then falls out as "not 2xx" below.
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(payload.toString().toByteArray()) }

            if (connection.responseCode !in 200..299) {
                null
            } else {
                val text = connection.inputStream.bufferedReader().use { it.readText() }
                json.parseToJsonElement(text).jsonObject
            }
        } catch (_: IOException) {
            // Unreachable portal, TLS failure, timeout: all the same answer to a pairing
            // screen — this phone pairs without an attestation.
            null
        } catch (_: IllegalArgumentException) {
            // A malformed base URL is a build-time configuration mistake, not a runtime one.
            null
        } finally {
            connection?.disconnect()
        }
    }
}
