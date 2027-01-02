package com.jeffers.phonediary.i18n

import com.jeffers.phonediary.R
import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.UpdateStatusOutcome
import com.jeffers.phonediary.data.UpdateStatusState
import com.jeffers.phonediary.screens.attestationLevelRes
import com.jeffers.phonediary.screens.hardeningProfileLabelRes
import com.jeffers.phonediary.screens.pendingActionRes
import com.jeffers.phonediary.screens.readCategoryRes
import com.jeffers.phonediary.screens.readableSlugFallback
import com.jeffers.phonediary.screens.updateOutcomeText
import com.jeffers.phonediary.screens.updatePolicyText
import com.jeffers.phonediary.screens.verifiedBlockedStateRes
import com.jeffers.phonediary.ui.LocaleTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

class LocaleTimeAndSecurityLocalizationTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val spanish = Locale.forLanguageTag("es-ES")

    @Test
    fun `shortDateTime formats in the device locale and normalizes exotic spaces`() {
        val instant = 1796598900000L // 2026-12-06 15:15 in America/Los_Angeles

        val en = LocaleTime.shortDateTime(instant, zone, Locale.US)
        val es = LocaleTime.shortDateTime(instant, zone, spanish)

        assertTrue("English should contain 3:15 PM: $en", en.contains("3:15 PM"))
        assertTrue("English should contain Dec 6, 2026: $en", en.contains("Dec 6, 2026"))
        assertTrue("Spanish should contain 15:15: $es", es.contains("15:15"))
        assertTrue("Spanish should contain 2026: $es", es.contains("2026"))
        assertFalse("English must not contain narrow no-break space", en.contains('\u202F'))
        assertFalse("English must not contain no-break space", en.contains('\u00A0'))
        assertFalse("Spanish must not contain narrow no-break space", es.contains('\u202F'))
        assertFalse("Spanish must not contain no-break space", es.contains('\u00A0'))
    }

    @Test
    fun `shortDate formats calendar dates in the device locale`() {
        val date = LocalDate.of(2031, 6, 1)

        assertEquals("Jun 1, 2031", LocaleTime.shortDate(date, Locale.US))
        assertTrue(LocaleTime.shortDate(date, spanish).contains("2031"))
    }

    @Test
    fun `formatIsoTimestamp parses Instant, OffsetDateTime, and LocalDate and falls back safely`() {
        val isoInstant = LocaleTime.formatIsoTimestamp("2026-12-06T23:15:00Z", zone, Locale.US)
        assertTrue("Instant should format in locale: $isoInstant", isoInstant.contains("Dec 6, 2026"))
        assertTrue("Instant should include localized time: $isoInstant", isoInstant.contains("3:15 PM"))

        val isoOffset = LocaleTime.formatIsoTimestamp("2026-12-06T15:15:00-08:00", zone, Locale.US)
        assertEquals(isoInstant, isoOffset)

        val isoDate = LocaleTime.formatIsoTimestamp("2031-06-01", zone, Locale.US)
        assertEquals("Jun 1, 2031", isoDate)

        assertEquals("not-a-timestamp", LocaleTime.formatIsoTimestamp("not-a-timestamp", zone, Locale.US))
        assertEquals("", LocaleTime.formatIsoTimestamp("", zone, Locale.US))
        assertEquals("   ", LocaleTime.formatIsoTimestamp("   ", zone, Locale.US))
    }

    @Test
    fun `verifiedBlockedStateRes maps booleans and read errors to localized states`() {
        val owner =
            DeviceOwnerStatus(
                isOwner = true,
                restrictions = emptyList(),
                uninstallBlocked = true,
                userControlDisabled = false,
                suspendedPackages = emptyList(),
                hiddenPackages = emptyList(),
                lockTaskPackages = emptyList(),
                privateDns = "",
                vpn = "",
                frpAccounts = 0,
                readState = DeviceOwnerStatusReadState.CONFIRMED_OWNER,
            )
        val errored = owner.copy(readErrors = listOf("uninstall_block"))

        assertEquals(
            R.string.device_owner_state_blocked,
            verifiedBlockedStateRes(owner, setOf("uninstall_block"), blocked = true),
        )
        assertEquals(
            R.string.device_owner_state_not_blocked,
            verifiedBlockedStateRes(owner, setOf("user_control"), blocked = false),
        )
        assertEquals(
            R.string.device_owner_could_not_verify,
            verifiedBlockedStateRes(errored, setOf("uninstall_block"), blocked = true),
        )
    }

    @Test
    fun `hardening profile and update policy map known values and fall back safely`() {
        assertEquals(
            R.string.device_owner_hardening_dev,
            hardeningProfileLabelRes(ManagedDevicePolicy.HardeningProfile.DEV),
        )
        assertEquals(
            R.string.device_owner_hardening_standard,
            hardeningProfileLabelRes(ManagedDevicePolicy.HardeningProfile.STANDARD),
        )
        assertEquals(
            R.string.device_owner_hardening_strict,
            hardeningProfileLabelRes(ManagedDevicePolicy.HardeningProfile.STRICT),
        )
        assertEquals(R.string.device_owner_value_unknown, hardeningProfileLabelRes(null))

        assertEquals(R.string.device_owner_update_policy_automatic, updatePolicyText("")?.resId)
        assertEquals(R.string.device_owner_update_policy_automatic, updatePolicyText("automatic")?.resId)
        assertEquals(R.string.device_owner_update_policy_frozen, updatePolicyText("frozen")?.resId)
        val windowed = updatePolicyText("windowed 02:00–05:00")
        assertEquals(R.string.device_owner_update_policy_windowed, windowed?.resId)
        assertEquals(listOf("02:00–05:00"), windowed?.args)
        assertNull(updatePolicyText("custom_mode"))

        assertEquals(
            R.string.device_owner_update_awaiting_parent,
            updateOutcomeText(UpdateStatusState(outcome = UpdateStatusOutcome.AWAITING_PARENT)).resId,
        )
        val failedWithDetail =
            updateOutcomeText(UpdateStatusState(outcome = UpdateStatusOutcome.FAILED, detail = "timeout"))
        assertEquals(R.string.device_owner_update_failed_with_detail, failedWithDetail.resId)
        assertEquals(listOf("timeout"), failedWithDetail.args)
    }

    @Test
    fun `proof read categories, pending actions, and attestation levels map known values and fall back safely`() {
        assertEquals(R.string.proof_category_diary, readCategoryRes("diary"))
        assertEquals(R.string.proof_category_location_precise, readCategoryRes("location_precise"))
        assertEquals(R.string.proof_category_screen_text, readCategoryRes("screen_text"))
        assertEquals(R.string.proof_category_calls, readCategoryRes("calls"))
        assertEquals(R.string.proof_category_sms, readCategoryRes("sms"))
        assertNull(readCategoryRes("unknown_category_slug"))

        assertEquals(R.string.proof_action_delete_family, pendingActionRes("delete_family"))
        assertEquals(R.string.proof_action_reset_device, pendingActionRes("reset_device"))
        assertEquals(R.string.proof_action_unenroll, pendingActionRes("unenroll"))
        assertNull(pendingActionRes("future_cosign_action"))

        assertEquals(R.string.proof_attestation_strongbox, attestationLevelRes("strongbox"))
        assertEquals(R.string.proof_attestation_tee, attestationLevelRes("tee"))
        assertEquals(R.string.proof_attestation_software, attestationLevelRes("software"))
        assertEquals(R.string.proof_attestation_unknown, attestationLevelRes("unexpected"))

        assertEquals("Unknown category slug", readableSlugFallback("unknown_category_slug"))
        assertEquals("future cosign action", readableSlugFallback("future_cosign_action", capitalizeFirst = false))
        assertEquals("", readableSlugFallback("   "))
    }
}
