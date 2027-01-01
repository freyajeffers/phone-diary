package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.NetworkGuardrails
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.OsUpdateMode
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.OsUpdatePolicy
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.WifiSecurityFloor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime

/**
 * The three controls of the signed policy that are not user restrictions.
 *
 * These are the halves that can be reasoned about without a `DevicePolicyManager`: what the
 * document says, what the platform call would be given, and what counts as "in force". The
 * platform calls themselves are proven on a device (and, for the typed `Bundle` the browser
 * reads, by the Robolectric test beside this one) — a stub that returns defaults can only
 * prove that the code compiles.
 */
class DeviceOwnerGuardrailsTest {
    private fun policy(json: String): ManagedDevicePolicy = ManagedDevicePolicy.fromBody(json)

    @Test
    fun `parses the browser, wireless and update blocks`() {
        val parsed =
            policy(
                """
                {"device_owner":{
                  "browser_policy":{"enabled":true,"packages":["com.android.chrome"],"safe_search":false,"youtube_restricted":true},
                  "network_guardrails":{
                    "min_wifi_security":"personal",
                    "wifi_ssid_allowlist":["Home Wi-Fi","School"],
                    "lock_wifi_config":true,
                    "lock_airplane_mode":true,
                    "lock_data_roaming":true,
                    "lock_mobile_network_config":true,
                    "lock_location_config":true
                  },
                  "os_update":{"mode":"windowed","window":{"start":"02:00","end":"04:00"},"stale_after_days":21}
                }}
                """.trimIndent(),
            )

        val browser = requireNotNull(parsed.browserPolicy)
        assertEquals(setOf("com.android.chrome"), browser.packages)
        assertFalse(browser.safeSearch)
        assertTrue(browser.youtubeRestricted)

        val network = requireNotNull(parsed.networkGuardrails)
        assertEquals(WifiSecurityFloor.PERSONAL, network.minWifiSecurity)
        assertEquals(setOf("Home Wi-Fi", "School"), network.wifiSsidAllowlist)
        assertTrue(network.lockWifiConfig)
        assertTrue(network.lockAirplaneMode)
        assertTrue(network.lockDataRoaming)
        assertTrue(network.lockMobileNetworkConfig)
        assertTrue(network.lockLocationConfig)
        assertFalse(network.isInert)

        val update = requireNotNull(parsed.osUpdate)
        assertEquals(OsUpdateMode.WINDOWED, update.mode)
        assertEquals(LocalTime.of(2, 0), update.window?.start)
        assertEquals(21, update.staleAfterDays)
    }

    @Test
    fun `an absent browser block is no control, and a present one is the default control`() {
        assertNull(policy("""{"device_owner":{}}""").browserPolicy)
        assertNull(policy("""{"device_owner":{"browser_policy":{"enabled":false}}}""").browserPolicy)

        // Presence is consent: the portal writes the block only when the parent ticked it, so
        // an object without `enabled` is the control switched on with its safe defaults.
        val bare = requireNotNull(policy("""{"device_owner":{"browser_policy":{}}}""").browserPolicy)
        assertTrue(bare.safeSearch)
        assertTrue(bare.youtubeRestricted)
    }

    @Test
    fun `browser packages keep their shape and fall back to the three Chromium browsers`() {
        val filtered =
            requireNotNull(
                policy(
                    """{"device_owner":{"browser_policy":{"packages":["com.android.chrome","not a package","", "com.brave.browser"]}}}""",
                ).browserPolicy,
            )
        assertEquals(setOf("com.android.chrome", "com.brave.browser"), filtered.packages)

        val unset = requireNotNull(policy("""{"device_owner":{"browser_policy":{}}}""").browserPolicy)
        assertEquals(ManagedDevicePolicyGuardrails.DEFAULT_BROWSER_PACKAGES, unset.effectivePackages())

        val many =
            requireNotNull(
                policy(
                    """{"device_owner":{"browser_policy":{"packages":[
                    "com.a.one","com.a.two","com.a.three","com.a.four","com.a.five",
                    "com.a.six","com.a.seven","com.a.eight","com.a.nine"]}}}""",
                ).browserPolicy,
            )
        // Truncated, never rejected: the ninth entry is dropped and the first eight still apply.
        assertEquals(ManagedDevicePolicyGuardrails.MAX_PACKAGES, many.packages.size)
    }

    @Test
    fun `the browser bundle is typed the way Chromium reads it`() {
        val entries =
            ManagedBrowserRestrictions.entries(
                ManagedDevicePolicyGuardrails.BrowserPolicy(safeSearch = true, youtubeRestricted = true),
            )

        assertEquals("off", entries[ManagedBrowserRestrictions.DNS_OVER_HTTPS_MODE])
        assertEquals(1, entries[ManagedBrowserRestrictions.INCOGNITO_MODE_AVAILABILITY])
        assertEquals(true, entries[ManagedBrowserRestrictions.FORCE_GOOGLE_SAFE_SEARCH])
        assertEquals(2, entries[ManagedBrowserRestrictions.FORCE_YOUTUBE_RESTRICT])
    }

    @Test
    fun `safe search and YouTube can be left alone without dropping the other two rules`() {
        val entries =
            ManagedBrowserRestrictions.entries(
                ManagedDevicePolicyGuardrails.BrowserPolicy(safeSearch = false, youtubeRestricted = false),
            )

        assertEquals(2, entries.size)
        assertFalse(entries.containsKey(ManagedBrowserRestrictions.FORCE_GOOGLE_SAFE_SEARCH))
        assertFalse(entries.containsKey(ManagedBrowserRestrictions.FORCE_YOUTUBE_RESTRICT))
        assertEquals("off", entries[ManagedBrowserRestrictions.DNS_OVER_HTTPS_MODE])
    }

    @Test
    fun `the browser sentence names every browser and every rule`() {
        val sentence =
            ManagedBrowserRestrictions.describe(
                ManagedDevicePolicyGuardrails.BrowserPolicy(packages = setOf("com.android.chrome")),
            )

        assertEquals("com.android.chrome: DoH off, incognito blocked, SafeSearch on, YouTube restricted", sentence)
    }

    @Test
    fun `browser domain lists normalize, drop invalid patterns, and cap at 100 entries`() {
        val parsed =
            requireNotNull(
                policy(
                    """
                    {"device_owner":{"browser_policy":{
                      "enabled":true,
                      "url_allowlist":["  KhanAcademy.org. ","https://bad.example.com","school.edu","khanacademy.org","192.168.1.1"],
                      "url_blocklist":["*","video.example.com","bad domain.com","example.com/path",""]
                    }}}
                    """.trimIndent(),
                ).browserPolicy,
            )

        assertEquals(listOf("khanacademy.org", "school.edu"), parsed.urlAllowlist)
        assertEquals(listOf("*", "video.example.com"), parsed.urlBlocklist)

        val entries = ManagedBrowserRestrictions.entries(parsed)
        assertEquals("""["khanacademy.org","school.edu"]""", entries[ManagedBrowserRestrictions.URL_ALLOWLIST])
        assertEquals("""["*","video.example.com"]""", entries[ManagedBrowserRestrictions.URL_BLOCKLIST])

        val summary =
            ManagedBrowserRestrictions.describe(
                parsed.copy(packages = setOf("com.android.chrome")),
            )
        assertEquals(
            "com.android.chrome: DoH off, incognito blocked, SafeSearch on, YouTube restricted, 2 allowed sites, 2 blocked sites",
            summary,
        )

        val empty = requireNotNull(policy("""{"device_owner":{"browser_policy":{"url_allowlist":[],"url_blocklist":[]}}}""").browserPolicy)
        assertTrue(empty.urlAllowlist.isEmpty())
        assertTrue(empty.urlBlocklist.isEmpty())
        assertFalse(ManagedBrowserRestrictions.entries(empty).containsKey(ManagedBrowserRestrictions.URL_ALLOWLIST))
        assertFalse(ManagedBrowserRestrictions.entries(empty).containsKey(ManagedBrowserRestrictions.URL_BLOCKLIST))

        val manyJson = (1..105).joinToString(",") { "\"site$it.example.com\"" }
        val capped =
            requireNotNull(
                policy("""{"device_owner":{"browser_policy":{"url_blocklist":[$manyJson]}}}""").browserPolicy,
            )
        assertEquals(ManagedDevicePolicyGuardrails.MAX_URL_RULES, capped.urlBlocklist.size)
        assertEquals("site1.example.com", capped.urlBlocklist.first())
        assertEquals("site100.example.com", capped.urlBlocklist.last())
    }

    @Test
    fun `each wireless lock maps to one user restriction and nothing else`() {
        val none = NetworkGuardrails()
        assertTrue(none.isInert)
        assertEquals(emptySet<String>(), WifiGuardrails.restrictions(none))

        val all =
            NetworkGuardrails(
                minWifiSecurity = WifiSecurityFloor.ENTERPRISE,
                wifiSsidAllowlist = setOf("School"),
                lockWifiConfig = true,
                lockAirplaneMode = true,
                lockDataRoaming = true,
                lockMobileNetworkConfig = true,
                lockLocationConfig = true,
            )
        assertFalse(all.isInert)
        assertEquals(
            setOf(
                DeviceOwnerRestrictions.ADD_WIFI_CONFIG,
                DeviceOwnerRestrictions.AIRPLANE_MODE,
                DeviceOwnerRestrictions.DATA_ROAMING,
                DeviceOwnerRestrictions.CONFIG_MOBILE_NETWORKS,
                DeviceOwnerRestrictions.CONFIG_LOCATION,
            ),
            WifiGuardrails.restrictions(all),
        )
    }

    @Test
    fun `a floor and an allowlist are not user restrictions`() {
        // They are platform calls on Android 13, so a policy that sets only them writes no
        // restriction — the `NetworkGuardrails` object is what carries them.
        val floorsOnly = NetworkGuardrails(minWifiSecurity = WifiSecurityFloor.PERSONAL)
        assertEquals(emptySet<String>(), WifiGuardrails.restrictions(floorsOnly))
        assertFalse(floorsOnly.isInert)
    }

    @Test
    fun `a network name is accepted at the platform's own bounds and refused beyond them`() {
        assertTrue(ManagedDevicePolicyGuardrails.validSsid("Home Wi-Fi"))
        assertTrue(ManagedDevicePolicyGuardrails.validSsid("a".repeat(ManagedDevicePolicyGuardrails.MAX_SSID_LENGTH)))
        assertFalse(ManagedDevicePolicyGuardrails.validSsid(""))
        assertFalse(ManagedDevicePolicyGuardrails.validSsid("a".repeat(ManagedDevicePolicyGuardrails.MAX_SSID_LENGTH + 1)))
        assertFalse(ManagedDevicePolicyGuardrails.validSsid("bad\u0000name"))
    }

    @Test
    fun `invalid network names are dropped one by one rather than failing the block`() {
        val network =
            requireNotNull(
                policy(
                    // A 33-character name is one the platform refuses; the good name beside it
                    // still lands, because the whole list is not thrown away over one entry.
                    """{"device_owner":{"network_guardrails":{"wifi_ssid_allowlist":["Good","${"a".repeat(33)}","Good"]}}}""",
                ).networkGuardrails,
            )

        assertEquals(setOf("Good"), network.wifiSsidAllowlist)
    }

    @Test
    fun `the legacy ssids key is read when the allowlist key is absent`() {
        val network =
            requireNotNull(
                policy("""{"device_owner":{"network_guardrails":{"ssids":["Home"]}}}""").networkGuardrails,
            )

        assertEquals(setOf("Home"), network.wifiSsidAllowlist)
    }

    @Test
    fun `an unknown update mode is automatic and an out-of-range staleness is the default`() {
        val unknown =
            requireNotNull(
                policy("""{"device_owner":{"os_update":{"mode":"on-full-moon","stale_after_days":0}}}""").osUpdate,
            )

        assertEquals(OsUpdateMode.AUTOMATIC, unknown.mode)
        assertEquals(ManagedDevicePolicyGuardrails.DEFAULT_STALE_AFTER_DAYS, unknown.staleAfterDays)

        val tooHigh =
            requireNotNull(
                policy(
                    """{"device_owner":{"os_update":{"stale_after_days":${ManagedDevicePolicyGuardrails.MAX_STALE_AFTER_DAYS + 1}}}}""",
                ).osUpdate,
            )
        assertEquals(ManagedDevicePolicyGuardrails.DEFAULT_STALE_AFTER_DAYS, tooHigh.staleAfterDays)
    }

    @Test
    fun `a windowed policy without a window installs in the default overnight window`() {
        val update = requireNotNull(policy("""{"device_owner":{"os_update":{"mode":"windowed"}}}""").osUpdate)

        assertEquals(
            LocalTime.parse(ManagedDevicePolicyGuardrails.DEFAULT_WINDOW_START),
            update.effectiveWindow().start,
        )
        assertEquals(
            LocalTime.parse(ManagedDevicePolicyGuardrails.DEFAULT_WINDOW_END),
            update.effectiveWindow().end,
        )
    }

    @Test
    fun `the install window is expressed in minutes and only on the half hour`() {
        assertEquals(
            120 to 240,
            OsUpdateControl.windowMinutes(ManagedDevicePolicy.DailyWindow(LocalTime.of(2, 0), LocalTime.of(4, 0))),
        )
        // Across midnight: 23:00-01:00 is a two-hour window, not a negative one.
        assertEquals(
            1380 to 60,
            OsUpdateControl.windowMinutes(ManagedDevicePolicy.DailyWindow(LocalTime.of(23, 0), LocalTime.of(1, 0))),
        )
        // The platform rejects a window that does not start and end on a half hour, and one
        // that is zero minutes long is a window with nothing in it.
        assertNull(
            OsUpdateControl.windowMinutes(ManagedDevicePolicy.DailyWindow(LocalTime.of(2, 15), LocalTime.of(4, 0))),
        )
        assertNull(
            OsUpdateControl.windowMinutes(ManagedDevicePolicy.DailyWindow(LocalTime.of(2, 0), LocalTime.of(2, 0))),
        )
        assertEquals(
            120 to 150,
            OsUpdateControl.windowMinutes(ManagedDevicePolicy.DailyWindow(LocalTime.of(2, 0), LocalTime.of(2, 30))),
        )
    }

    @Test
    fun `a waiting security patch is late only after the whole allowance has passed`() {
        val now = 100L * OsUpdateControl.DAY_MILLIS
        val received = now - 14L * OsUpdateControl.DAY_MILLIS
        val securityPatch = android.app.admin.SystemUpdateInfo.SECURITY_PATCH_STATE_TRUE

        assertTrue(OsUpdateControl.isStale(received, securityPatch, now, staleAfterDays = 14))
        assertFalse(OsUpdateControl.isStale(received + 1, securityPatch, now, staleAfterDays = 14))
        // Not a security patch, or a receive time the platform did not give: nothing to say.
        assertFalse(
            OsUpdateControl.isStale(
                received,
                android.app.admin.SystemUpdateInfo.SECURITY_PATCH_STATE_FALSE,
                now,
                staleAfterDays = 14,
            ),
        )
        assertFalse(OsUpdateControl.isStale(0L, securityPatch, now, staleAfterDays = 14))
    }

    @Test
    fun `pending days never go negative`() {
        val now = 10L * OsUpdateControl.DAY_MILLIS
        assertEquals(3L, OsUpdateControl.pendingAgeDays(now - 3L * OsUpdateControl.DAY_MILLIS, now))
        assertEquals(0L, OsUpdateControl.pendingAgeDays(now + OsUpdateControl.DAY_MILLIS, now))
        assertEquals(0L, OsUpdateControl.pendingAgeDays(0L, now))
    }

    @Test
    fun `a freeze describes itself as a freeze`() {
        val update = OsUpdatePolicy(mode = OsUpdateMode.FREEZE)
        assertEquals(OsUpdateMode.FREEZE, update.mode)
        // `window` is irrelevant to a freeze, and the default window is still the one a
        // later switch to WINDOWED would use rather than an empty one.
        assertEquals(LocalTime.of(2, 0), update.effectiveWindow().start)
    }
}
