package com.jeffers.phonediary.device

import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.ui.PdWindowSizeClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W10-02: what kind of device this is, and what a Wi-Fi-only tablet reports instead of a
 * permission it cannot grant.
 *
 * Two halves. The first is the classification with no Android in it: every branch of the
 * form factor, telephony and attestation rules, at the values that decide them. The second
 * is a Robolectric read on a tablet-shaped configuration — the plan's "missing-telephony
 * unit suite, 0 NPEs" — because the defect this guards against is a resolver that throws
 * on a device with no SIM, not a resolver that answers wrongly.
 */
@RunWith(RobolectricTestRunner::class)
class DeviceCapabilitiesTest {
    @Test
    fun `a phone-shaped panel that can place calls is a phone`() {
        val capabilities =
            DeviceCapabilities.describe(
                smallestWidthDp = 411,
                windowWidthDp = 411,
                hasTelephony = true,
                hasTelephonyData = true,
                foldable = false,
                freeformWindows = false,
                multiUser = MultiUserPosture.SINGLE_USER,
                attestation = AttestationPosture.TEE,
            )
        assertEquals(FormFactor.PHONE, capabilities.formFactor)
        assertEquals(Telephony.VOICE_SMS_DATA, capabilities.telephony)
    }

    @Test
    fun `a Wi-Fi-only panel 600dp wide or more is a tablet`() {
        val capabilities =
            DeviceCapabilities.describe(
                smallestWidthDp = 800,
                windowWidthDp = 1024,
                hasTelephony = false,
                hasTelephonyData = false,
                foldable = false,
                freeformWindows = false,
                multiUser = MultiUserPosture.SINGLE_USER,
                attestation = AttestationPosture.TEE,
            )
        assertEquals(FormFactor.TABLET, capabilities.formFactor)
        // The whole point: no SIM is a fact about the hardware, not a missing permission.
        assertEquals(Telephony.NONE, capabilities.telephony)
        // The window decides the layout bucket; the panel decides the form factor.
        assertEquals(PdWindowSizeClass.EXPANDED, capabilities.windowSizeClass)
    }

    @Test
    fun `a tablet in split screen is still a tablet`() {
        assertEquals(FormFactor.TABLET, DeviceCapabilities.formFactorFor(800, false, false))
        // ... while the window it is drawing into is a phone's width.
        val narrow =
            DeviceCapabilities.describe(
                800,
                380,
                hasTelephony = false,
                hasTelephonyData = false,
                foldable = false,
                freeformWindows = false,
                multiUser = MultiUserPosture.SINGLE_USER,
                attestation = AttestationPosture.TEE,
            )
        assertEquals(PdWindowSizeClass.COMPACT, narrow.windowSizeClass)
        assertEquals(FormFactor.TABLET, narrow.formFactor)
    }

    @Test
    fun `voice without data is said as voice`() {
        val voiceOnly =
            DeviceCapabilities.describe(
                411,
                411,
                hasTelephony = true,
                hasTelephonyData = false,
                foldable = false,
                freeformWindows = false,
                multiUser = MultiUserPosture.SINGLE_USER,
                attestation = AttestationPosture.TEE,
            )
        assertEquals(Telephony.VOICE_SMS, voiceOnly.telephony)
    }

    @Test
    fun `a window that could not be measured is unknown rather than a guess`() {
        assertEquals(FormFactor.UNKNOWN, DeviceCapabilities.formFactorFor(0, true, false))
        assertEquals(FormFactor.UNKNOWN, DeviceCapabilities.formFactorFor(-1, true, false))
    }

    @Test
    fun `a SIM-less device with freeform windows is a desktop`() {
        // Android's desktop mode: the freeform window feature is what it advertises, and a
        // handset with a SIM never reaches this branch.
        assertEquals(FormFactor.DESKTOP, DeviceCapabilities.formFactorFor(411, false, true))
        assertEquals(FormFactor.PHONE, DeviceCapabilities.formFactorFor(411, true, true))
    }

    @Test
    fun `an emulator is virtual, not a security chip`() {
        assertEquals(
            true,
            DeviceCapabilities.isVirtual(
                fingerprint = "google/sdk_gphone64_arm64/emu64a:14/UE1A/1234:userdebug/dev-keys",
                hardware = "ranchu",
                product = "sdk_gphone64_arm64",
                model = "sdk_gphone64_arm64",
                manufacturer = "Google",
            ),
        )
        assertEquals(
            "Waydroid is the only Android this host can run, and it must not claim a TEE",
            true,
            DeviceCapabilities.isVirtual(
                fingerprint = "waydroid/lineage_waydroid_arm64/waydroid:13/TQ3A/1234:userdebug/test-keys",
                hardware = "ranchu",
                product = "lineage_waydroid_arm64",
                model = "WayDroid",
                manufacturer = "Waydroid",
            ),
        )
        assertEquals(
            false,
            DeviceCapabilities.isVirtual(
                fingerprint = "samsung/r9sxxx/r9s:14/UP1A/1234:user/release-keys",
                hardware = "qcom",
                product = "r9sxxx",
                model = "SM-F741U",
                manufacturer = "samsung",
            ),
        )
    }

    @Test
    fun `every reported value comes from a closed vocabulary`() {
        val info =
            DeviceCapabilities
                .describe(
                    800,
                    1024,
                    hasTelephony = false,
                    hasTelephonyData = false,
                    foldable = true,
                    freeformWindows = true,
                    multiUser = MultiUserPosture.PRIMARY_OF_MANY,
                    attestation = AttestationPosture.STRONGBOX,
                ).asInfo()

        assertEquals("tablet", info["form_factor"])
        assertEquals("expanded", info["window_size_class"])
        assertEquals("none", info["telephony_capabilities"])
        assertEquals("true", info["fold_capable"])
        assertEquals("true", info["freeform_windows"])
        assertEquals("primary_of_many", info["multi_user_posture"])
        assertEquals("strongbox", info["attestation_posture"])
        // Seven keys, no more: the whitelist on the server is closed too.
        assertEquals(7, info.size)
    }

    @Test
    @Config(qualifiers = "sw800dp-w1024dp-h768dp-mdpi")
    fun `a tablet read on Robolectric reports a tablet and no telephony`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val capabilities = DeviceCapabilities.read(context)

        // Robolectric's shadow package manager has no telephony features, which is exactly
        // the image a Wi-Fi tablet presents; the read must answer, not throw.
        assertEquals(FormFactor.TABLET, capabilities.formFactor)
        assertEquals(Telephony.NONE, capabilities.telephony)
        assertEquals(PdWindowSizeClass.EXPANDED, capabilities.windowSizeClass)
        assertFalse("no hinge in the shadow", capabilities.foldable)
        assertEquals("the read is total", 7, capabilities.asInfo().size)
    }

    @Test
    @Config(qualifiers = "sw411dp-w411dp-h891dp-mdpi")
    fun `a phone read on Robolectric answers without a SIM either`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val capabilities = DeviceCapabilities.read(context)

        assertEquals(FormFactor.PHONE, capabilities.formFactor)
        assertEquals(PdWindowSizeClass.COMPACT, capabilities.windowSizeClass)
        assertEquals(411, capabilities.windowWidthDp)
    }

    @Test
    fun `the wire spelling of a bucket is the one the portal reads`() {
        assertEquals("compact", PdWindowSizeClass.COMPACT.wireValue())
        assertEquals("medium", PdWindowSizeClass.MEDIUM.wireValue())
        assertEquals("expanded", PdWindowSizeClass.EXPANDED.wireValue())
        assertEquals("large", PdWindowSizeClass.LARGE.wireValue())
        assertEquals("extra_large", PdWindowSizeClass.EXTRA_LARGE.wireValue())
        // No bucket needs a value outside the server's own list, which is validated.
        assertEquals(
            5,
            PdWindowSizeClass.entries
                .map { it.wireValue() }
                .toSet()
                .size,
        )
    }

    @Test
    fun `a window narrower than the page keeps the phone's arithmetic`() {
        val capabilities =
            DeviceCapabilities.describe(
                411,
                411,
                hasTelephony = true,
                hasTelephonyData = true,
                foldable = false,
                freeformWindows = false,
                multiUser = MultiUserPosture.SINGLE_USER,
                attestation = AttestationPosture.TEE,
            )
        assertEquals(PdWindowSizeClass.COMPACT, capabilities.windowSizeClass)
        assertEquals(
            411.dp,
            com.jeffers.phonediary.ui
                .pdPageWidth(capabilities.windowWidthDp.dp),
        )
    }
}
