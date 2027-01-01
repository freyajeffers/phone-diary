package com.jeffers.phonediary.admin

import android.content.Context
import android.os.Bundle
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.BrowserPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * The managed configuration pushed to Chromium-based browsers.
 *
 * `DevicePolicyManager#setApplicationRestrictions` is the only way a Device Owner can
 * reach inside a browser, and the browser decides what the keys mean. Chrome, Brave and
 * Edge are Chromium and read the same four entries, which is why one bundle serves all of
 * them; a browser that does not read them ignores unknown keys rather than failing. None
 * of this is a claim about Firefox: its DNS-over-HTTPS setting is not exposed through
 * managed configuration at all, and the portal says so where a parent would assume
 * otherwise.
 *
 * The values are typed on purpose. `setApplicationRestrictions` stores a Bundle and the
 * browser reads each key with the type its own `app_restrictions.xml` declares, so an
 * `IncognitoModeAvailability` written as the string "1" is not the integer 1 a Chromium
 * build looks for — it would read as "no preference" and leave incognito available while
 * the portal said it was blocked.
 */
object ManagedBrowserRestrictions {
    const val DNS_OVER_HTTPS_MODE: String = "DnsOverHttpsMode"
    const val INCOGNITO_MODE_AVAILABILITY: String = "IncognitoModeAvailability"
    const val FORCE_GOOGLE_SAFE_SEARCH: String = "ForceGoogleSafeSearch"
    const val FORCE_YOUTUBE_RESTRICT: String = "ForceYouTubeRestrict"
    const val URL_ALLOWLIST: String = "URLAllowlist"
    const val URL_BLOCKLIST: String = "URLBlocklist"

    /** Chromium's value for "disabled"; 0 is "available" and 2 is "forced". */
    const val INCOGNITO_DISABLED: Int = 1

    /** Chromium's strictest YouTube restriction; 1 is moderate, 0 is off. */
    const val YOUTUBE_STRICT: Int = 2

    /** The entries every configured browser receives, typed as Chromium reads them. */
    fun entries(policy: BrowserPolicy): Map<String, Any> =
        buildMap {
            put(DNS_OVER_HTTPS_MODE, "off")
            put(INCOGNITO_MODE_AVAILABILITY, INCOGNITO_DISABLED)
            if (policy.safeSearch) put(FORCE_GOOGLE_SAFE_SEARCH, true)
            if (policy.youtubeRestricted) put(FORCE_YOUTUBE_RESTRICT, YOUTUBE_STRICT)
            if (policy.urlAllowlist.isNotEmpty()) put(URL_ALLOWLIST, encodeUrlList(policy.urlAllowlist))
            if (policy.urlBlocklist.isNotEmpty()) put(URL_BLOCKLIST, encodeUrlList(policy.urlBlocklist))
        }

    /** Encodes a list of domain patterns as the JSON array string Chromium reads from a Bundle. */
    fun encodeUrlList(domains: List<String>): String = JsonArray(domains.map(::JsonPrimitive)).toString()

    /** The same entries as the Bundle the platform call takes. */
    fun bundle(entries: Map<String, Any>): Bundle =
        Bundle().apply {
            entries.forEach { (key, value) ->
                when (value) {
                    is Int -> putInt(key, value)
                    is Boolean -> putBoolean(key, value)
                    else -> putString(key, value.toString())
                }
            }
        }

    /**
     * Whether a read-back bundle carries what was written, as the same kind of value.
     *
     * The comparison is by kind on purpose. `setApplicationRestrictions` stores a `Bundle`,
     * and a browser reads each key with the type its own `app_restrictions.xml` declares: an
     * `IncognitoModeAvailability` written as the string "1" is not the integer 1 a Chromium
     * build looks for, it reads as "no preference", and incognito stays available while the
     * portal says it is blocked. Comparing `toString()` would call those two the same value
     * and turn this check into a rubber stamp. An integer is allowed to come back widened
     * (a `Long` for an `Int` is still the same number); a string is never allowed to stand in
     * for a number. A missing key is a mismatch: the browser would fall back to its own
     * default, which is the state this control exists to prevent.
     */
    fun matches(
        applied: Bundle,
        expected: Map<String, Any>,
    ): Boolean = expected.all { (key, value) -> sameValue(applied, key, value) }

    private fun sameValue(
        applied: Bundle,
        key: String,
        expected: Any,
    ): Boolean {
        if (!applied.containsKey(key)) return false
        return when (expected) {
            is Int -> applied.getInt(key, expected + 1) == expected
            is Boolean -> applied.getBoolean(key, !expected) == expected
            else -> applied.getString(key) == expected
        }
    }

    /** The sentence the child's status screen shows, or "" when the control is off. */
    fun describe(policy: BrowserPolicy): String {
        val names = policy.effectivePackages().sorted().joinToString(", ")
        val safeSearch = if (policy.safeSearch) "SafeSearch on" else "SafeSearch unchanged"
        val youtube = if (policy.youtubeRestricted) "YouTube restricted" else "YouTube unchanged"
        val parts = mutableListOf("DoH off", "incognito blocked", safeSearch, youtube)
        if (policy.urlAllowlist.isNotEmpty()) {
            val count = policy.urlAllowlist.size
            parts += if (count == 1) "1 allowed site" else "$count allowed sites"
        }
        if (policy.urlBlocklist.isNotEmpty()) {
            val count = policy.urlBlocklist.size
            parts += if (count == 1) "1 blocked site" else "$count blocked sites"
        }
        return "$names: ${parts.joinToString(", ")}"
    }

    /**
     * Writes the bundle to every configured browser and reads each one back.
     *
     * A package that is not installed is still configured: the platform keeps application
     * restrictions for a package that is installed later, which is what makes "block DoH
     * in the browser they install tomorrow" possible. Its read-back cannot be verified
     * until then, so it is not counted as a failure.
     */
    fun apply(
        context: Context,
        policy: BrowserPolicy,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(android.app.admin.DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val expected = entries(policy)
        val packages = policy.effectivePackages()
        val verified =
            packages.count { packageName ->
                runCatching {
                    manager.setApplicationRestrictions(admin, packageName, bundle(expected))
                    val applied = manager.getApplicationRestrictions(admin, packageName)
                    if (applied.isEmpty) {
                        !isInstalled(context, packageName)
                    } else {
                        matches(applied, expected)
                    }
                }.getOrDefault(false)
            }
        BrowserRestrictionStore.remember(context, packages)
        CaptureLog.forContext(context).record(
            "DO_BROWSER_POLICY_APPLIED",
            "${policy.effectivePackages().size} browser(s) managed; $verified verified",
        )
        return verified == packages.size
    }

    /**
     * Removes the bundle from the browsers this app configured.
     *
     * The list comes from storage rather than the current policy: a parent who removes a
     * package from the editor still needs the old bundle taken off that browser, and the
     * current policy no longer names it.
     */
    fun clear(context: Context) {
        val manager = context.getSystemService(android.app.admin.DevicePolicyManager::class.java) ?: return
        val admin = PhoneDiaryAdmin.component(context)
        val remembered = BrowserRestrictionStore.remembered(context)
        remembered.forEach { packageName ->
            runCatching { manager.setApplicationRestrictions(admin, packageName, Bundle()) }
        }
        if (remembered.isNotEmpty()) {
            CaptureLog.forContext(context).record(
                "DO_BROWSER_POLICY_CLEARED",
                "${remembered.size} browser(s) released",
            )
        }
        BrowserRestrictionStore.forget(context)
    }

    private fun isInstalled(
        context: Context,
        packageName: String,
    ): Boolean = runCatching { context.packageManager.getPackageInfo(packageName, 0) }.isSuccess
}

/**
 * Which browsers this app last configured.
 *
 * Storage rather than the current policy, because the packages that need releasing are the
 * ones the previous policy named — the editor has already forgotten them by then.
 */
private object BrowserRestrictionStore {
    private const val PREFS: String = "device_owner_guardrails"
    private const val APPLIED_PACKAGES: String = "browser_packages"

    fun remember(
        context: Context,
        packages: Set<String>,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(APPLIED_PACKAGES, HashSet(packages))
            .apply()
    }

    fun remembered(context: Context): Set<String> =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(APPLIED_PACKAGES, emptySet())
            .orEmpty()
            .toSet()

    fun forget(context: Context) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(APPLIED_PACKAGES)
            .apply()
    }
}
