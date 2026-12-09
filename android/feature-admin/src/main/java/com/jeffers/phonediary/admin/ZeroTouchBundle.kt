package com.jeffers.phonediary.admin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * What a parent's zero-touch QR says to a phone that is not paired yet.
 *
 * The Enterprise provisioning QR already carries an opaque
 * `PROVISIONING_ADMIN_EXTRAS_BUNDLE`; the portal fills it with five flat keys. Flat, and
 * named in lower snake case, because the bundle is decoded by whoever wrote the QR, and a
 * nested document turns a one-key typo into "the whole QR is broken" with nothing on the
 * phone able to say which key.
 *
 * Nothing here touches Android: [parse] takes a map, so the rules that decide whether a QR
 * is trustworthy are unit-tested without a Bundle, a factory reset, or a device. The
 * Bundle adapter lives in [ZeroTouchEnrollmentHandler], which is the only caller that can
 * be wrong about `getString` returning null for a non-string value.
 *
 * The token is never logged, echoed into an error message, or included in a result: it is
 * a one-use credential, and a crash report is a place credentials go to be copied. Every
 * refusal names the *field*, which is what a parent needs and what an attacker already
 * knows.
 */
object ZeroTouchKeys {
    /** `DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE`, spelled out. */
    const val EXTRAS = "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE"

    const val PORTAL_URL = "portal_url"
    const val SUPABASE_URL = "supabase_url"
    const val TOKEN = "token"
    const val NICKNAME = "nickname"
    const val PROFILE = "profile"

    const val FULLY_MANAGED = "fully_managed"
    const val MANAGED_PROFILE = "managed_profile"

    /** The keys a QR must carry; `profile` is the one with a default. */
    val REQUIRED = listOf(PORTAL_URL, SUPABASE_URL, TOKEN, NICKNAME)
}

/** Why a QR was refused. The field is named; the token never is. */
enum class ZeroTouchRefusal {
    NO_EXTRAS,
    MISSING_FIELD,
    BAD_URL,
    BAD_TOKEN,
    BAD_NICKNAME,
    UNKNOWN_PROFILE,
}

/** Either a bundle worth staging, or the reason it is not. */
sealed interface ZeroTouchParse {
    data class Accepted(
        val bundle: ZeroTouchBundle,
    ) : ZeroTouchParse

    data class Rejected(
        val reason: ZeroTouchRefusal,
        val field: String = "",
    ) : ZeroTouchParse
}

/**
 * A validated provisioning hand-off.
 *
 * `token` is 32 random bytes as 43 url-safe characters — the server stores only its
 * SHA-256, so this value exists on the phone for the length of one redemption and nowhere
 * else afterwards. `nickname`, `portalUrl` and `supabaseUrl` travel with it so the phone
 * needs no keyboard and no second configuration step on the setup wizard.
 */
data class ZeroTouchBundle(
    val portalUrl: String,
    val supabaseUrl: String,
    val token: String,
    val nickname: String,
    val profile: String,
) {
    /** The staged form. Keys are the QR's own, so a staged bundle reads like a scanned one. */
    fun toJson(): String =
        buildJsonObject {
            put(ZeroTouchKeys.PORTAL_URL, portalUrl)
            put(ZeroTouchKeys.SUPABASE_URL, supabaseUrl)
            put(ZeroTouchKeys.TOKEN, token)
            put(ZeroTouchKeys.NICKNAME, nickname)
            put(ZeroTouchKeys.PROFILE, profile)
        }.toString()

    /** True when the token can no longer be worth spending: see `provisioning_tokens`. */
    fun isStale(
        nowMillis: Long,
        stagedAtMillis: Long,
    ): Boolean = nowMillis - stagedAtMillis > TOKEN_TTL_MILLIS

    companion object {
        /** Fifteen minutes, matching `rpc_create_provisioning_token_v1`'s default TTL. */
        const val TOKEN_TTL_MILLIS = 15 * 60_000L

        private const val MAX_URL_LENGTH = 200
        private const val MAX_NICKNAME_LENGTH = 60
        private const val TOKEN_LENGTH = 43

        private val tokenPattern = Regex("^[A-Za-z0-9_-]{43}$")
        private val loopbackHosts = setOf("127.0.0.1", "localhost", "[::1]")

        /**
         * Validates the five keys. `fields` is the QR's extras bundle; a null value means
         * the key was present and not a string, which is a refusal rather than a default.
         */
        fun parse(fields: Map<String, String?>): ZeroTouchParse {
            if (fields.isEmpty()) return ZeroTouchParse.Rejected(ZeroTouchRefusal.NO_EXTRAS)
            for (name in ZeroTouchKeys.REQUIRED) {
                if (fields[name].isNullOrBlank()) {
                    return ZeroTouchParse.Rejected(ZeroTouchRefusal.MISSING_FIELD, name)
                }
            }

            val portalUrl = fields[ZeroTouchKeys.PORTAL_URL].orEmpty().trim()
            if (!acceptableUrl(portalUrl)) {
                return ZeroTouchParse.Rejected(ZeroTouchRefusal.BAD_URL, ZeroTouchKeys.PORTAL_URL)
            }
            val supabaseUrl = fields[ZeroTouchKeys.SUPABASE_URL].orEmpty().trim()
            if (!acceptableUrl(supabaseUrl)) {
                return ZeroTouchParse.Rejected(ZeroTouchRefusal.BAD_URL, ZeroTouchKeys.SUPABASE_URL)
            }

            val token = fields[ZeroTouchKeys.TOKEN].orEmpty().trim()
            if (!tokenPattern.matches(token)) {
                return ZeroTouchParse.Rejected(ZeroTouchRefusal.BAD_TOKEN, ZeroTouchKeys.TOKEN)
            }

            val nickname = fields[ZeroTouchKeys.NICKNAME].orEmpty().trim()
            if (nickname.isEmpty() || nickname.length > MAX_NICKNAME_LENGTH || hasControl(nickname)) {
                return ZeroTouchParse.Rejected(ZeroTouchRefusal.BAD_NICKNAME, ZeroTouchKeys.NICKNAME)
            }

            val profile = fields[ZeroTouchKeys.PROFILE]?.trim().orEmpty().ifEmpty { ZeroTouchKeys.FULLY_MANAGED }
            if (profile != ZeroTouchKeys.FULLY_MANAGED && profile != ZeroTouchKeys.MANAGED_PROFILE) {
                return ZeroTouchParse.Rejected(ZeroTouchRefusal.UNKNOWN_PROFILE, ZeroTouchKeys.PROFILE)
            }

            return ZeroTouchParse.Accepted(
                ZeroTouchBundle(
                    portalUrl = portalUrl,
                    supabaseUrl = supabaseUrl,
                    token = token,
                    nickname = nickname,
                    profile = profile,
                ),
            )
        }

        /**
         * Reads a staged bundle back. Null means the stored text is not one — a Keystore
         * that changed under it, a payload written by an older build, corruption.
         *
         * It parses through [parse], so a staged bundle is held to exactly the rules a
         * scanned one is: there is no second, laxer reader for data that has been on disk.
         */
        fun fromJson(text: String): ZeroTouchBundle? {
            val element =
                runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
            val fields =
                ZeroTouchKeys.REQUIRED
                    .plus(ZeroTouchKeys.PROFILE)
                    .associateWith { name ->
                        val value = element[name] ?: return@associateWith null
                        runCatching { value.jsonPrimitive.content }.getOrNull()
                    }
            return (parse(fields) as? ZeroTouchParse.Accepted)?.bundle
        }

        /**
         * HTTPS, or HTTP on this machine.
         *
         * A provisioning token over cleartext is a token given to the network, so plain
         * HTTP is refused — except for loopback, which is how the local stack and the
         * portal's own test harness serve a QR, and which never leaves the handset.
         */
        private fun acceptableUrl(value: String): Boolean {
            if (value.isEmpty() || value.length > MAX_URL_LENGTH || value.any { it.isWhitespace() }) {
                return false
            }
            val host =
                value
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .substringBefore('/')
                    .substringBefore('?')
                    .substringAfter('@')
                    .substringBefore(':')
            if (host.isEmpty()) return false
            return if (value.startsWith("https://")) true else value.startsWith("http://") && host in loopbackHosts
        }

        private fun hasControl(value: String): Boolean = value.any { it.isISOControl() }
    }
}
