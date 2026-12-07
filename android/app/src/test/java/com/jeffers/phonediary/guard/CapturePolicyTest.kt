package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.CapturePolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class CapturePolicyTest {
    private fun body(capture: String) = """{"rules":{"capture":$capture}}"""

    @Test
    fun `defaults are ten seconds for screen text and app opens`() {
        val defaults = CapturePolicy.fromPolicyBody("""{"rules":{}}""")
        assertEquals(10L, defaults.screenTextSeconds)
        assertEquals(10L, defaults.appOpenSeconds)
        assertEquals(600L, defaults.usageReseedSeconds)
        assertEquals(15L, defaults.syncMinutes)
        assertEquals(900L, defaults.locationSeconds)
        assertEquals(listOf("gps", "network"), defaults.locationProviders)
    }

    @Test
    fun `a malformed policy falls back rather than breaking capture`() {
        assertEquals(CapturePolicy.DEFAULT, CapturePolicy.fromPolicyBody(null))
        assertEquals(CapturePolicy.DEFAULT, CapturePolicy.fromPolicyBody("not json"))
        assertEquals(CapturePolicy.DEFAULT, CapturePolicy.fromPolicyBody("""{"rules":{"capture":[]}}"""))
    }

    @Test
    fun `values are used as given inside their range`() {
        val policy =
            CapturePolicy.fromPolicyBody(
                body("""{"screen_text_seconds":30,"app_open_seconds":5,"usage_reseed_seconds":120,"sync_minutes":60}"""),
            )
        assertEquals(30L, policy.screenTextSeconds)
        assertEquals(5L, policy.appOpenSeconds)
        assertEquals(120L, policy.usageReseedSeconds)
        assertEquals(60L, policy.syncMinutes)
    }

    @Test
    fun `out-of-range values are clamped, not trusted`() {
        val low = CapturePolicy.fromPolicyBody(body("""{"screen_text_seconds":0,"sync_minutes":1}"""))
        assertEquals(5L, low.screenTextSeconds)
        assertEquals(15L, low.syncMinutes)

        val high = CapturePolicy.fromPolicyBody(body("""{"screen_text_seconds":99999,"app_open_seconds":86400}"""))
        assertEquals(600L, high.screenTextSeconds)
        assertEquals(3600L, high.appOpenSeconds)
    }

    @Test
    fun `a non-numeric interval falls back for that key only`() {
        val policy = CapturePolicy.fromPolicyBody(body("""{"screen_text_seconds":"often","app_open_seconds":3}"""))
        assertEquals(10L, policy.screenTextSeconds)
        assertEquals(3L, policy.appOpenSeconds)
    }

    @Test
    fun `location interval and providers come from the policy`() {
        val policy =
            CapturePolicy.fromPolicyBody(
                body("""{"location_seconds":300,"location_providers":["network","gps"]}"""),
            )
        assertEquals(300L, policy.locationSeconds)
        // Order is kept: "network first" is a real preference on a phone with weak GPS.
        assertEquals(listOf("network", "gps"), policy.locationProviders)
    }

    @Test
    fun `the location interval is clamped like every other interval`() {
        assertEquals(60L, CapturePolicy.fromPolicyBody(body("""{"location_seconds":1}""")).locationSeconds)
        assertEquals(86400L, CapturePolicy.fromPolicyBody(body("""{"location_seconds":999999}""")).locationSeconds)
    }

    @Test
    fun `an unknown provider is dropped, and none left means the defaults`() {
        val mixed =
            CapturePolicy.fromPolicyBody(
                body("""{"location_providers":["gps","teleport"]}"""),
            )
        assertEquals(listOf("gps"), mixed.locationProviders)

        // A policy naming only nonsense must not switch location off by accident.
        val nonsense = CapturePolicy.fromPolicyBody(body("""{"location_providers":["teleport"]}"""))
        assertEquals(CapturePolicy.DEFAULT_LOCATION_PROVIDERS, nonsense.locationProviders)
    }
}
