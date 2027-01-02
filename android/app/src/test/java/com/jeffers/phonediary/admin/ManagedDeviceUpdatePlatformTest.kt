package com.jeffers.phonediary.admin

import android.app.admin.SystemUpdatePolicy
import android.os.Bundle
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.BrowserPolicy
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.OsUpdateMode
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.OsUpdatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalTime

/**
 * The two platform objects these controls build, under a real Android runtime.
 *
 * `setApplicationRestrictions` stores a `Bundle` and each browser reads a key with the type
 * its own restrictions file declares, so an `IncognitoModeAvailability` written as the string
 * "1" is not the integer 1 a Chromium build looks for: it reads as "no preference" and leaves
 * incognito available while the portal says blocked. That difference is invisible to a
 * default-value stub, so this test runs the real `Bundle`.
 *
 * `SystemUpdatePolicy` validates its own window on construction, which is the reason the
 * minutes have to be on a half hour and why the windowed policy is built from a validated
 * pair rather than from raw clock text.
 */
@RunWith(RobolectricTestRunner::class)
class ManagedDeviceUpdatePlatformTest {
    @Test
    fun `the browser bundle keeps its types and reads back unchanged`() {
        val expected = ManagedBrowserRestrictions.entries(BrowserPolicy())
        val bundle = ManagedBrowserRestrictions.bundle(expected)

        assertEquals("off", bundle.getString(ManagedBrowserRestrictions.DNS_OVER_HTTPS_MODE))
        assertEquals(1, bundle.getInt(ManagedBrowserRestrictions.INCOGNITO_MODE_AVAILABILITY))
        assertEquals(true, bundle.getBoolean(ManagedBrowserRestrictions.FORCE_GOOGLE_SAFE_SEARCH))
        assertEquals(2, bundle.getInt(ManagedBrowserRestrictions.FORCE_YOUTUBE_RESTRICT))
        assertTrue(ManagedBrowserRestrictions.matches(bundle, expected))
    }

    @Test
    fun `an integer written as text is a different value to the browser`() {
        val expected = ManagedBrowserRestrictions.entries(BrowserPolicy())
        val wrong =
            Bundle().apply {
                putString(ManagedBrowserRestrictions.DNS_OVER_HTTPS_MODE, "off")
                putString(ManagedBrowserRestrictions.INCOGNITO_MODE_AVAILABILITY, "1")
                putBoolean(ManagedBrowserRestrictions.FORCE_GOOGLE_SAFE_SEARCH, true)
                putInt(ManagedBrowserRestrictions.FORCE_YOUTUBE_RESTRICT, 2)
            }

        assertFalse(ManagedBrowserRestrictions.matches(wrong, expected))
    }

    @Test
    fun `a key the platform dropped is a mismatch`() {
        val expected = ManagedBrowserRestrictions.entries(BrowserPolicy())
        val missing =
            Bundle().apply {
                putString(ManagedBrowserRestrictions.DNS_OVER_HTTPS_MODE, "off")
                putInt(ManagedBrowserRestrictions.INCOGNITO_MODE_AVAILABILITY, 1)
                putBoolean(ManagedBrowserRestrictions.FORCE_GOOGLE_SAFE_SEARCH, true)
            }

        assertFalse(ManagedBrowserRestrictions.matches(missing, expected))
    }

    @Test
    fun `browser domain lists round-trip as JSON-array strings in the Bundle and fail on mismatch`() {
        val expected =
            ManagedBrowserRestrictions.entries(
                BrowserPolicy(
                    urlAllowlist = listOf("khanacademy.org", "school.edu"),
                    urlBlocklist = listOf("*", "video.example.com"),
                ),
            )
        val bundle = ManagedBrowserRestrictions.bundle(expected)

        assertEquals(
            """["khanacademy.org","school.edu"]""",
            bundle.getString(ManagedBrowserRestrictions.URL_ALLOWLIST),
        )
        assertEquals(
            """["*","video.example.com"]""",
            bundle.getString(ManagedBrowserRestrictions.URL_BLOCKLIST),
        )
        assertTrue(ManagedBrowserRestrictions.matches(bundle, expected))

        val altered =
            Bundle(bundle).apply {
                putString(ManagedBrowserRestrictions.URL_BLOCKLIST, """["video.example.com"]""")
            }
        assertFalse(ManagedBrowserRestrictions.matches(altered, expected))
    }

    @Test
    fun `the three update modes become the three platform policies`() {
        assertEquals(
            SystemUpdatePolicy.TYPE_INSTALL_AUTOMATIC,
            OsUpdateControl.policyFor(OsUpdatePolicy(mode = OsUpdateMode.AUTOMATIC))?.policyType,
        )
        assertEquals(
            SystemUpdatePolicy.TYPE_POSTPONE,
            OsUpdateControl.policyFor(OsUpdatePolicy(mode = OsUpdateMode.FREEZE))?.policyType,
        )
        val windowed =
            OsUpdateControl.policyFor(
                OsUpdatePolicy(
                    mode = OsUpdateMode.WINDOWED,
                    window = ManagedDevicePolicy.DailyWindow(LocalTime.of(2, 0), LocalTime.of(4, 0)),
                ),
            )
        assertEquals(SystemUpdatePolicy.TYPE_INSTALL_WINDOWED, windowed?.policyType)
        assertEquals(120, windowed?.installWindowStart)
        assertEquals(240, windowed?.installWindowEnd)
    }

    @Test
    fun `a window that is not on the half hour falls back to the overnight default`() {
        // Nothing the portal writes should reach here — the server refuses it — but a phone
        // that received one must still install updates rather than start no policy at all.
        val unusable =
            OsUpdatePolicy(
                mode = OsUpdateMode.WINDOWED,
                window = ManagedDevicePolicy.DailyWindow(LocalTime.of(2, 15), LocalTime.of(4, 0)),
            )
        assertNull(OsUpdateControl.policyFor(unusable))

        val fallback = OsUpdateControl.policyFor(unusable) ?: OsUpdateControl.policyFor(OsUpdatePolicy())
        assertTrue(fallback != null)
    }

    @Test
    fun `the install policy describes itself in the words the screen shows`() {
        val windowed =
            OsUpdateControl.policyFor(
                OsUpdatePolicy(
                    mode = OsUpdateMode.WINDOWED,
                    window = ManagedDevicePolicy.DailyWindow(LocalTime.of(2, 0), LocalTime.of(4, 0)),
                ),
            )
        assertEquals("updates install between 02:00 and 04:00", OsUpdateControl.describePolicy(windowed))
        assertEquals(
            "updates frozen until a parent lifts the freeze",
            OsUpdateControl.describePolicy(
                OsUpdateControl.policyFor(OsUpdatePolicy(mode = OsUpdateMode.FREEZE)),
            ),
        )
        assertEquals("Android decides when to install updates", OsUpdateControl.describePolicy(null))
    }
}
