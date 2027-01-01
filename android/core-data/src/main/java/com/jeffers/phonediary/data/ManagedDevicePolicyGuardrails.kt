package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalTime

/*
 * Browser, wireless and system-update controls of the signed `device_owner` policy.
 *
 * These are the three groups a Device Owner can only express through a dedicated platform
 * call rather than a user restriction, and they are parsed here rather than in the class
 * that carries them so the "closed, additive" rule stays readable: an absent block is an
 * absent control, a malformed block falls back to the safe default, and nothing in this
 * file touches Android.
 */

internal fun JsonObject.guardrailString(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.guardrailBoolean(key: String): Boolean? =
    guardrailString(key)?.let { value ->
        when (value.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

internal fun JsonObject.guardrailStrings(key: String): List<String> =
    ((this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }).orEmpty()

internal fun JsonObject.guardrailObject(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.guardrailWindow(key: String): ManagedDevicePolicy.DailyWindow? {
    val window = guardrailObject(key) ?: return null
    val start = window.guardrailString("start")?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
    val end = window.guardrailString("end")?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
    if (start == null || end == null || start == end) return null
    return ManagedDevicePolicy.DailyWindow(start, end)
}

/**
 * The managed browser, Wi-Fi and Android-update blocks.
 *
 * Every member is a plain value: the policy is signed, the phone stores it verbatim, and a
 * decision about what to write to `DevicePolicyManager` belongs to the module that owns
 * that manager. Keeping the shapes here means the parser, the portal contract and the
 * Supabase shape validator can be read side by side.
 */
object ManagedDevicePolicyGuardrails {
    /** The three blocks, read once so the policy parser stays a list of field assignments. */
    data class Parsed(
        val browser: BrowserPolicy? = null,
        val network: NetworkGuardrails? = null,
        val update: OsUpdatePolicy? = null,
    )

    /** Reads all three blocks from the signed `device_owner` object. */
    fun of(owner: JsonObject): Parsed =
        Parsed(
            browser = browserPolicy(owner),
            network = networkGuardrails(owner),
            update = osUpdate(owner),
        )

    /** Bounds mirror the Supabase validator; a longer list is truncated, never rejected. */
    const val MAX_PACKAGES: Int = 8
    const val MAX_SSIDS: Int = 8
    const val MAX_SSID_LENGTH: Int = 32
    const val MAX_URL_RULES: Int = 100
    const val MAX_DOMAIN_LENGTH: Int = 253
    const val DEFAULT_STALE_AFTER_DAYS: Int = 14
    const val MAX_STALE_AFTER_DAYS: Int = 90

    /** Android requires a windowed install window to start and end on a half hour. */
    const val WINDOW_STEP_MINUTES: Int = 30
    const val DEFAULT_WINDOW_START: String = "02:00"
    const val DEFAULT_WINDOW_END: String = "04:00"

    /**
     * Which browsers receive the managed configuration.
     *
     * All three are Chromium: they read the same restriction keys, so one bundle serves all
     * of them. A browser that does not read these keys ignores an unknown entry, which is
     * why a parent-added package is still worth writing to — but Firefox for Android cannot
     * be configured this way at all, and the portal says so instead of pretending.
     */
    val DEFAULT_BROWSER_PACKAGES: Set<String> =
        setOf(
            "com.android.chrome",
            "com.brave.browser",
            "com.microsoft.emmx",
        )

    data class BrowserPolicy(
        val packages: Set<String> = emptySet(),
        val safeSearch: Boolean = true,
        val youtubeRestricted: Boolean = true,
        val urlAllowlist: List<String> = emptyList(),
        val urlBlocklist: List<String> = emptyList(),
    ) {
        /** The packages to write to; an empty list means the three default browsers. */
        fun effectivePackages(): Set<String> = packages.ifEmpty { DEFAULT_BROWSER_PACKAGES }
    }

    /** The three floors Android exposes; `OPEN` is "no floor" and is the reset value. */
    enum class WifiSecurityFloor {
        OPEN,
        PERSONAL,
        ENTERPRISE,
    }

    data class NetworkGuardrails(
        val minWifiSecurity: WifiSecurityFloor = WifiSecurityFloor.OPEN,
        val wifiSsidAllowlist: Set<String> = emptySet(),
        val lockWifiConfig: Boolean = false,
        val lockAirplaneMode: Boolean = false,
        val lockDataRoaming: Boolean = false,
        val lockMobileNetworkConfig: Boolean = false,
        val lockLocationConfig: Boolean = false,
    ) {
        /** True when every field is at its platform default and applying would do nothing. */
        val isInert: Boolean
            get() =
                minWifiSecurity == WifiSecurityFloor.OPEN &&
                    wifiSsidAllowlist.isEmpty() &&
                    !lockWifiConfig &&
                    !lockAirplaneMode &&
                    !lockDataRoaming &&
                    !lockMobileNetworkConfig &&
                    !lockLocationConfig
    }

    enum class OsUpdateMode {
        AUTOMATIC,
        WINDOWED,
        FREEZE,
    }

    data class OsUpdatePolicy(
        val mode: OsUpdateMode = OsUpdateMode.AUTOMATIC,
        val window: ManagedDevicePolicy.DailyWindow? = null,
        val staleAfterDays: Int = DEFAULT_STALE_AFTER_DAYS,
    ) {
        /** The window a windowed policy installs in; the default when none is given. */
        fun effectiveWindow(): ManagedDevicePolicy.DailyWindow =
            window ?: ManagedDevicePolicy.DailyWindow(
                LocalTime.parse(DEFAULT_WINDOW_START),
                LocalTime.parse(DEFAULT_WINDOW_END),
            )
    }

    /** The browser block, or null when it is absent or explicitly switched off. */
    fun browserPolicy(owner: JsonObject): BrowserPolicy? {
        val block = owner.guardrailObject("browser_policy") ?: return null
        if (block.guardrailBoolean("enabled") == false) return null
        return BrowserPolicy(
            packages =
                block
                    .guardrailStrings("packages")
                    .map(String::trim)
                    .filter(ManagedDevicePolicy.Companion::validPackage)
                    .distinct()
                    .take(MAX_PACKAGES)
                    .toSet(),
            safeSearch = block.guardrailBoolean("safe_search") ?: true,
            youtubeRestricted = block.guardrailBoolean("youtube_restricted") ?: true,
            urlAllowlist = parseDomainList(block, "url_allowlist"),
            urlBlocklist = parseDomainList(block, "url_blocklist"),
        )
    }

    private fun parseDomainList(
        block: JsonObject,
        key: String,
    ): List<String> =
        block
            .guardrailStrings(key)
            .map { raw ->
                val trimmed = raw.trim().lowercase()
                if (trimmed == "*") "*" else trimmed.trimEnd('.')
            }.filter(::validDomainRule)
            .distinct()
            .take(MAX_URL_RULES)

    /** The Wi-Fi and cellular block, or null when absent. An all-default block is inert. */
    fun networkGuardrails(owner: JsonObject): NetworkGuardrails? {
        val block = owner.guardrailObject("network_guardrails") ?: return null
        return NetworkGuardrails(
            minWifiSecurity = wifiFloor(block.guardrailString("min_wifi_security")),
            wifiSsidAllowlist =
                (block.guardrailStrings("wifi_ssid_allowlist").ifEmpty { block.guardrailStrings("ssids") })
                    .map(String::trim)
                    .filter(::validSsid)
                    .distinct()
                    .take(MAX_SSIDS)
                    .toSet(),
            lockWifiConfig = block.guardrailBoolean("lock_wifi_config") ?: false,
            lockAirplaneMode = block.guardrailBoolean("lock_airplane_mode") ?: false,
            lockDataRoaming = block.guardrailBoolean("lock_data_roaming") ?: false,
            lockMobileNetworkConfig = block.guardrailBoolean("lock_mobile_network_config") ?: false,
            lockLocationConfig = block.guardrailBoolean("lock_location_config") ?: false,
        )
    }

    /** The Android-update block, or null when absent. */
    fun osUpdate(owner: JsonObject): OsUpdatePolicy? {
        val block = owner.guardrailObject("os_update") ?: return null
        val staleAfterDays =
            block
                .guardrailString("stale_after_days")
                ?.toIntOrNull()
                ?.takeIf { it in 1..MAX_STALE_AFTER_DAYS }
                ?: DEFAULT_STALE_AFTER_DAYS
        return OsUpdatePolicy(
            mode =
                block
                    .guardrailString("mode")
                    ?.uppercase()
                    ?.let { value -> runCatching { OsUpdateMode.valueOf(value) }.getOrNull() }
                    ?: OsUpdateMode.AUTOMATIC,
            window = block.guardrailWindow("window"),
            staleAfterDays = staleAfterDays,
        )
    }

    /**
     * A 1–32 character SSID, as the platform accepts it.
     *
     * Spaces and punctuation are legitimate in a network name, so only control characters
     * are refused; the length bound is the platform's own and applying a longer one fails
     * the whole Wi-Fi policy rather than the single bad entry.
     */
    fun validSsid(value: String): Boolean {
        val lengthOk = value.length in 1..MAX_SSID_LENGTH
        return lengthOk && value.none { it.isISOControl() }
    }

    private val ipv4Pattern = Regex("^[0-9]+(\\.[0-9]+){3}$")
    private val domainLabelPattern = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")

    /**
     * A Chromium domain rule: `*` (match all) or a bare DNS hostname up to 253 characters,
     * with no scheme, path, port, whitespace, or raw IPv4 address.
     */
    fun validDomainRule(value: String): Boolean {
        if (value == "*") return true
        if (value.length !in 1..MAX_DOMAIN_LENGTH) return false
        if (value.any { it.isISOControl() || it.isWhitespace() } || ipv4Pattern.matches(value)) return false
        val labels = value.split('.')
        return labels.size >= 2 && labels.all { domainLabelPattern.matches(it) }
    }

    private fun wifiFloor(value: String?): WifiSecurityFloor =
        when (value?.lowercase()) {
            "personal" -> WifiSecurityFloor.PERSONAL
            "enterprise" -> WifiSecurityFloor.ENTERPRISE
            else -> WifiSecurityFloor.OPEN
        }
}
