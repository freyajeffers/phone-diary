package com.jeffers.phonediary.screens

import android.content.Context
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Shared plain-language copy catalog and UI formatters for Android screens.
 *
 * Reads the repository-level `plain-language-copy.json` catalog (packaged into APK assets on
 * Android and loaded from `contracts/` on the JVM test classpath) so Portal and Android render
 * identical plain-language labels for every shared domain enum.
 */
@Suppress("TooManyFunctions")
object PlainLanguageCopy {
    private const val ASSET_NAME = "plain-language-copy.json"
    private const val RESOURCE_PATH = "/plain-language-copy.json"

    private val KNOWN_APPS: Map<String, String> =
        mapOf(
            "com.jeffers.phonediary" to "Phone Diary",
            "com.android.chrome" to "Chrome",
            "com.google.android.youtube" to "YouTube",
            "com.google.android.gm" to "Gmail",
            "com.google.android.apps.messaging" to "Messages",
            "com.whatsapp" to "WhatsApp",
            "com.instagram.android" to "Instagram",
            "com.snapchat.android" to "Snapchat",
            "com.zhiliaoapp.musically" to "TikTok",
            "com.discord" to "Discord",
            "org.mozilla.firefox" to "Firefox",
        )

    @Volatile
    private var catalog: Map<String, Map<String, String>> = loadFromClasspath()

    /** Ensures the JSON catalog is loaded from APK assets when running on Android. */
    fun ensureLoaded(context: Context) {
        if (catalog.isNotEmpty()) return
        val raw =
            runCatching {
                context.assets
                    .open(ASSET_NAME)
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
            }.getOrNull() ?: return
        val parsed = parseCatalog(raw)
        if (parsed.isNotEmpty()) {
            catalog = parsed
        }
    }

    /** Formats a boolean flag in plain language instead of raw `"true"` / `"false"`. */
    fun yesNo(value: Boolean): String = if (value) "Yes" else "No"

    /** Formats an epoch-millisecond timestamp using locale-aware medium date + short time. */
    fun formatEpochTimestamp(
        epochMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        if (epochMillis <= 0L) return "Never"
        val formatter =
            DateTimeFormatter
                .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                .withLocale(locale)
        return Instant
            .ofEpochMilli(epochMillis)
            .atZone(zone)
            .format(formatter)
            .replace('\u202F', ' ')
            .replace('\u00A0', ' ')
    }

    /** Formats an ISO-8601 timestamp string into a human-friendly localized date/time. */
    fun formatIsoTimestamp(
        iso: String?,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        fallback: String = "Unknown",
    ): String {
        val trimmed = iso?.trim().orEmpty()
        if (trimmed.isEmpty()) return fallback
        val instant =
            runCatching { Instant.parse(trimmed) }.getOrNull()
                ?: runCatching { OffsetDateTime.parse(trimmed).toInstant() }.getOrNull()
                ?: return fallback
        return formatEpochTimestamp(instant.toEpochMilli(), zone, locale)
    }

    /** Formats an Android package identifier as a friendly app name for primary UI copy. */
    fun formatAppName(
        packageName: String,
        context: Context? = null,
    ): String {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) return "Unknown app"
        if (context != null) {
            val resolved =
                runCatching {
                    val pm = context.packageManager
                    val info = pm.getApplicationInfo(trimmed, 0)
                    pm.getApplicationLabel(info).toString().trim()
                }.getOrNull()
            if (!resolved.isNullOrBlank() && resolved != trimmed) {
                return resolved
            }
        }
        val lower = trimmed.lowercase(Locale.ROOT)
        KNOWN_APPS[lower]?.let { return it }
        if (!trimmed.contains('.')) return trimmed
        val lastSegment = trimmed.substringAfterLast('.')
        return humanizeIdentifier(lastSegment)
    }

    /** Formats a list of package identifiers as friendly app names. */
    fun formatAppList(
        packages: List<String>,
        emptyValue: String = "none",
        context: Context? = null,
    ): String {
        if (packages.isEmpty()) return emptyValue
        return packages.joinToString(", ") { formatAppName(it, context) }
    }

    fun commandKindLabel(raw: String?): String = lookup("commandKinds", raw, "Device action")

    fun commandStateLabel(raw: String?): String = lookup("commandStates", raw, "Unknown")

    fun sensitiveReadCategoryLabel(raw: String?): String = lookup("sensitiveReadCategories", raw, "Records")

    fun custodyActionLabel(raw: String?): String = lookup("custodyActions", raw, "A protected household change")

    fun updateOutcomeLabel(raw: String?): String = lookup("updateOutcomes", raw, "Unknown")

    fun auditTableLabel(raw: String?): String = lookup("auditTables", raw, "Record")

    fun hardeningProfileLabel(raw: String?): String = lookup("hardeningProfiles", raw, "Unknown")

    fun attestationLevelLabel(raw: String?): String = lookup("attestationLevels", raw, "Not reported yet")

    private fun lookup(
        section: String,
        raw: String?,
        fallback: String,
    ): String {
        val key = raw?.trim().orEmpty()
        if (key.isEmpty()) return fallback
        val table = catalog[section].orEmpty()
        table[key]?.let { return it }
        table[key.lowercase(Locale.ROOT)]?.let { return it }
        table[key.uppercase(Locale.ROOT)]?.let { return it }
        return humanizeIdentifier(key)
    }

    private fun humanizeIdentifier(raw: String): String {
        val words =
            raw
                .trim()
                .replace('_', ' ')
                .replace('-', ' ')
                .trim()
        if (words.isEmpty()) return "Unknown"
        return words.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
        }
    }

    private fun loadFromClasspath(): Map<String, Map<String, String>> {
        val stream = PlainLanguageCopy::class.java.getResourceAsStream(RESOURCE_PATH) ?: return emptyMap()
        val raw = runCatching { stream.bufferedReader(Charsets.UTF_8).use { it.readText() } }.getOrNull()
        return if (raw.isNullOrBlank()) emptyMap() else parseCatalog(raw)
    }

    internal fun parseCatalog(raw: String): Map<String, Map<String, String>> {
        val result = mutableMapOf<String, Map<String, String>>()
        val sectionRegex = Regex(""""([A-Za-z0-9_]+)"\s*:\s*\{([^}]*)\}""")
        val entryRegex = Regex(""""((?:[^"\\]|\\.)*)"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        sectionRegex.findAll(raw).forEach { sectionMatch ->
            val section = sectionMatch.groupValues[1]
            val body = sectionMatch.groupValues[2]
            val entries = mutableMapOf<String, String>()
            entryRegex.findAll(body).forEach { entryMatch ->
                val key = unescapeJsonString(entryMatch.groupValues[1])
                val value = unescapeJsonString(entryMatch.groupValues[2])
                if (value.isNotEmpty()) {
                    entries[key] = value
                }
            }
            if (entries.isNotEmpty()) {
                result[section] = entries
            }
        }
        return result
    }

    private fun unescapeJsonString(text: String): String =
        text
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\n", "\n")
            .replace("\\t", "\t")
}
