package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Signed `web_filter` policy block for on-device local VPN DNS filtering.
 *
 * Canonical location is `rules.web_filter`, with fallback to `device_owner.web_filter`.
 * Filtering inspects DNS queries only and never decrypts HTTPS payloads or proxies traffic.
 */
data class WebFilterPolicy(
    val enabled: Boolean = false,
    val categories: Set<String> = emptySet(),
    val allowDomains: Set<String> = emptySet(),
    val blockDomains: Set<String> = emptySet(),
) {
    companion object {
        val ALLOWED_CATEGORIES: Set<String> =
            setOf(
                "adult",
                "gambling",
                "malware",
                "violence",
                "drugs",
                "social_media",
                "gaming",
                "streaming",
            )

        private const val MAX_DOMAINS = 200
        private val DOMAIN_PATTERN =
            Regex(
                "^(?=.{1,253}$)(?![0-9]{1,3}(?:\\.[0-9]{1,3}){3}$)(?!.*[\\s/:])(?!.*\\.\\.)" +
                    "(?![.-])(?!.*[.-]$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+" +
                    "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$",
            )

        fun normalizeDomain(raw: String): String = raw.trim().trim('.').lowercase()

        fun isValidDomain(raw: String): Boolean {
            val normalized = normalizeDomain(raw)
            return normalized.isNotEmpty() && DOMAIN_PATTERN.matches(normalized)
        }

        fun fromBody(body: String?): WebFilterPolicy {
            if (body.isNullOrBlank()) return WebFilterPolicy()
            val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                ?: return WebFilterPolicy()
            return fromRoot(root)
        }

        fun fromRoot(root: JsonObject): WebFilterPolicy {
            val rules = root["rules"] as? JsonObject
            val owner = (root["device_owner"] as? JsonObject) ?: (rules?.get("device_owner") as? JsonObject)
            val block = (rules?.get("web_filter") as? JsonObject) ?: (owner?.get("web_filter") as? JsonObject)
                ?: return WebFilterPolicy()
            return fromBlock(block)
        }

        fun fromBlock(block: JsonObject): WebFilterPolicy {
            val enabled =
                (block["enabled"] as? JsonPrimitive)
                    ?.contentOrNull
                    ?.equals("true", ignoreCase = true) == true
            val categories =
                readStrings(block, "categories")
                    .map { it.trim().lowercase() }
                    .filter { it in ALLOWED_CATEGORIES }
                    .toSet()
            val allowDomains =
                readStrings(block, "allow_domains")
                    .map(::normalizeDomain)
                    .filter(::isValidDomain)
                    .take(MAX_DOMAINS)
                    .toSet()
            val blockDomains =
                readStrings(block, "block_domains")
                    .map(::normalizeDomain)
                    .filter(::isValidDomain)
                    .take(MAX_DOMAINS)
                    .toSet()
            return WebFilterPolicy(
                enabled = enabled,
                categories = categories,
                allowDomains = allowDomains,
                blockDomains = blockDomains,
            )
        }

        private fun readStrings(
            obj: JsonObject,
            key: String,
        ): List<String> =
            ((obj[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
                .orEmpty()
    }
}
