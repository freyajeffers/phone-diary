package com.jeffers.phonediary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionCardsTest {
    @Test
    fun `both missing permissions show both cards`() {
        assertEquals(
            listOf(HomePermissionCard.ACCESSIBILITY, HomePermissionCard.NOTIFICATIONS),
            visiblePermissionCards(
                HomePermissionState(
                    accessibilityGranted = false,
                    notificationsGranted = false,
                ),
            ),
        )
    }

    @Test
    fun `granted permission cards are hidden`() {
        assertEquals(
            listOf(HomePermissionCard.NOTIFICATIONS),
            visiblePermissionCards(
                HomePermissionState(
                    accessibilityGranted = true,
                    notificationsGranted = false,
                ),
            ),
        )
        assertEquals(
            listOf(HomePermissionCard.ACCESSIBILITY),
            visiblePermissionCards(
                HomePermissionState(
                    accessibilityGranted = false,
                    notificationsGranted = true,
                ),
            ),
        )
        assertEquals(
            emptyList<HomePermissionCard>(),
            visiblePermissionCards(
                HomePermissionState(
                    accessibilityGranted = true,
                    notificationsGranted = true,
                ),
            ),
        )
    }

    @Test
    fun `the file system card appears only after consent and only while access is missing`() {
        val base = HomePermissionState(accessibilityGranted = true, notificationsGranted = true)

        assertEquals(
            "no consent yet: the card would ask for something the phone is not collecting",
            emptyList<HomePermissionCard>(),
            visiblePermissionCards(base),
        )
        assertEquals(
            "consent on, access missing: the card is the way to fix it",
            listOf(HomePermissionCard.FILE_SYSTEM),
            visiblePermissionCards(base.copy(fileSystemConsentOn = true)),
        )
        assertEquals(
            "consent on and access granted: nothing left to ask",
            emptyList<HomePermissionCard>(),
            visiblePermissionCards(base.copy(fileSystemConsentOn = true, fileSystemGranted = true)),
        )
        assertEquals(
            "access without consent is not a reason to prompt: the category is off",
            emptyList<HomePermissionCard>(),
            visiblePermissionCards(base.copy(fileSystemGranted = true)),
        )
    }

    @Test
    fun `a permission that is later revoked makes its card visible again`() {
        val granted = HomePermissionState(accessibilityGranted = true, notificationsGranted = true)
        val accessibilityRevoked = granted.copy(accessibilityGranted = false)
        val notificationsRevoked = granted.copy(notificationsGranted = false)

        assertEquals(
            listOf(HomePermissionCard.ACCESSIBILITY),
            visiblePermissionCards(accessibilityRevoked),
        )
        assertEquals(
            listOf(HomePermissionCard.NOTIFICATIONS),
            visiblePermissionCards(notificationsRevoked),
        )
    }

    @Test
    fun `call log access is prompted only after call log consent and only while missing`() {
        val base = HomePermissionState(accessibilityGranted = true, notificationsGranted = true)

        assertEquals(
            "no call-log consent: Android access is not requested",
            emptyList<HomePermissionCard>(),
            visiblePermissionCards(base.copy(callLogGranted = false)),
        )
        assertEquals(
            "call-log consent on and permission missing: show the runtime permission card",
            listOf(HomePermissionCard.CALL_LOG),
            visiblePermissionCards(base.copy(callLogConsentOn = true, callLogGranted = false)),
        )
        assertEquals(
            "call-log consent on and permission granted: no card remains",
            emptyList<HomePermissionCard>(),
            visiblePermissionCards(base.copy(callLogConsentOn = true, callLogGranted = true)),
        )
        assertEquals(
            "a device without telephony cannot fulfill a runtime permission request",
            emptyList<HomePermissionCard>(),
            visiblePermissionCards(
                base.copy(callLogConsentOn = true, callLogGranted = false, callLogAvailable = false),
            ),
        )
    }

    @Test
    fun `call log card uses the Android permission constant and an explicit launcher action`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/PermissionCards.kt"))
        assertTrue(source.contains("Manifest.permission.READ_CALL_LOG"))
        assertTrue(source.contains("callLogPermissionLauncher.launch(Manifest.permission.READ_CALL_LOG)"))
    }

    // -----------------------------------------------------------------------
    // The two Android 13+ / OEM guidances that used to be a sentence in a README.
    // -----------------------------------------------------------------------

    @Test
    fun `battery guidance shows until the phone is proven exempt`() {
        // An unknown read is not an exemption: the card may be unnecessary, but a phone that
        // stops recording overnight is the failure it exists to prevent.
        assertTrue(
            shouldShowBatteryGuidance(
                HomePermissionState(
                    accessibilityGranted = true,
                    notificationsGranted = true,
                    batteryUnrestricted = false,
                ),
            ),
        )
        assertFalse(
            shouldShowBatteryGuidance(
                HomePermissionState(
                    accessibilityGranted = false,
                    notificationsGranted = false,
                    batteryUnrestricted = true,
                ),
            ),
        )
    }

    @Test
    fun `the restricted settings guide needs both a restricted installer and a missing grant`() {
        val missingAccessibility =
            HomePermissionState(
                accessibilityGranted = false,
                notificationsGranted = false,
                restrictedSettingsMayApply = true,
            )
        val granted =
            HomePermissionState(
                accessibilityGranted = true,
                notificationsGranted = true,
                restrictedSettingsMayApply = true,
            )
        val playInstalled =
            HomePermissionState(
                accessibilityGranted = false,
                notificationsGranted = false,
                restrictedSettingsMayApply = false,
            )

        assertTrue(shouldShowRestrictedSettingsGuide(missingAccessibility))
        assertFalse(
            "a guide for a greyed-out switch is noise once the switch is on",
            shouldShowRestrictedSettingsGuide(granted),
        )
        assertFalse(
            "the Play Store never greys the switch out",
            shouldShowRestrictedSettingsGuide(playInstalled),
        )
    }

    @Test
    fun `an already granted accessibility does not hide a notification guide`() {
        // Android 13 gates notification access with the same switch, so the guide has to
        // follow either grant rather than only the accessibility one.
        assertTrue(
            shouldShowRestrictedSettingsGuide(
                HomePermissionState(
                    accessibilityGranted = true,
                    notificationsGranted = false,
                    restrictedSettingsMayApply = true,
                ),
            ),
        )
    }

    @Test
    fun `the guide is drawn above the switch it explains`() {
        // Reading order is the whole value of the card: a child who taps the accessibility
        // action first lands on a greyed-out toggle with no explanation, and has spent the
        // attempt the guide exists to save.
        val body =
            codeOnly(
                functionBody(
                    mainSource("java/com/jeffers/phonediary/PermissionCards.kt"),
                    "internal fun GuardSection(",
                ),
            )
        val guide = body.indexOf("RestrictedSettingsGuideCard()")
        val banners = body.indexOf("cards.forEach")
        assertTrue("the guide must be drawn at all", guide >= 0)
        assertTrue("the permission banners must be drawn at all", banners >= 0)
        assertTrue("the guide must come before the banners", guide < banners)
    }
}
