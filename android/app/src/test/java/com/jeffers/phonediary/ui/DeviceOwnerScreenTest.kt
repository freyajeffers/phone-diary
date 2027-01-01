package com.jeffers.phonediary.ui

import com.jeffers.phonediary.R
import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.admin.GraduationGate
import com.jeffers.phonediary.admin.UnenrollReport
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screens.UnenrollGuard
import com.jeffers.phonediary.screens.canReleaseLocally
import com.jeffers.phonediary.screens.graduationReportSentence
import com.jeffers.phonediary.screens.managementBadge
import com.jeffers.phonediary.screens.managementTextRes
import com.jeffers.phonediary.screens.verifiedBlockedStateRes
import com.jeffers.phonediary.stringResources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * The device-management surface's promises, read out of its own source and its own decisions.
 *
 * The first is that the evidence it shows is still there: the v0.5.8 lifecycle status is a
 * list of checks a parent can point at when a rule does not land, and moving the screen onto
 * the kit's cards must not quietly drop one. The second is who may unenrol the phone: nobody
 * local before the day the family promised, and the young adult herself on the day, with the
 * portal's signed command as the only other path (R10-ADV8-05).
 */
class DeviceOwnerScreenTest {
    private fun screen(): String = mainSource("java/com/jeffers/phonediary/screens/DeviceOwnerStatusScreen.kt")

    private fun notYet(day: String): GraduationGate.Decision = GraduationGate.Decision.NotYet(day)

    @Test
    fun `this phone cannot unenrol itself before the day it was promised`() {
        assertFalse(
            "a managed phone that could unenrol itself would have no management at all",
            UnenrollGuard.AVAILABLE_BEFORE_GRADUATION,
        )
        assertFalse(
            "no date written means no local path",
            UnenrollGuard.availableLocally(GraduationGate.Decision.NotSet),
        )
        assertFalse(
            "a date still ahead is still not the child's decision",
            UnenrollGuard.availableLocally(notYet("2031-06-01")),
        )
        val source = codeOnly(screen())
        assertTrue(
            "the button is wired to the calendar decision, not to a constant",
            source.contains("enabled = available && !busy"),
        )
        assertTrue(
            "the only local release is the graduation path",
            source.contains("DeviceOwnerUnenroller.unenrollSelf("),
        )
        assertFalse(
            "the signed-command path stays the portal's: nothing here calls it",
            source.contains("DeviceOwnerUnenroller.unenroll("),
        )
        assertTrue("the question is answered where it is asked", source.contains("PdDangerButton("))
    }

    @Test
    fun `on the day itself the young adult may release the phone`() {
        val strings = stringResources()
        assertTrue(
            "the promise is the whole point: on the day, no parent's signature is required",
            UnenrollGuard.availableLocally(GraduationGate.Decision.MayGraduate("2026-12-12")),
        )
        val mayGraduate = UnenrollGuard.explanation(GraduationGate.Decision.MayGraduate("2026-12-12"), Locale.US)
        assertEquals(R.string.unenroll_explanation_may_graduate, mayGraduate.resId)
        assertEquals(listOf("Dec 12, 2026"), mayGraduate.args)
        assertTrue(
            "and the catalog says so in the words she needs",
            strings.contains("without asking anyone"),
        )
        val notYetExplanation = UnenrollGuard.explanation(notYet("2031-06-01"), Locale.US)
        assertEquals(R.string.unenroll_explanation_not_yet, notYetExplanation.resId)
        assertEquals(listOf("Jun 1, 2031"), notYetExplanation.args)
    }

    @Test
    fun `the graduation answers are sentences, not error states`() {
        val strings = stringResources()
        assertEquals(
            R.string.unenroll_report_released,
            graduationReportSentence(
                UnenrollReport(authorized = true, ownerCleared = true, restoredSystemApps = 0, errors = emptyList()),
            ).resId,
        )
        assertTrue(strings.contains("no longer managed"))
        val partialFailure =
            graduationReportSentence(
                UnenrollReport(
                    authorized = true,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("restore_restrictions:boom"),
                ),
            )
        assertEquals(
            "a teardown that failed before the owner release did not release the phone",
            R.string.unenroll_report_still_managed,
            partialFailure.resId,
        )
        assertEquals(listOf("restore_restrictions:boom"), partialFailure.args)
        assertTrue(strings.contains("This phone is still managed."))
        assertEquals(
            "a system refusal of the final removal is named as a refusal",
            R.string.unenroll_report_android_refused,
            graduationReportSentence(
                UnenrollReport(
                    authorized = true,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("clear_device_owner:SecurityException", "clear_device_owner_rejected"),
                ),
            ).resId,
        )
        assertTrue(strings.contains("Android refused the final removal"))
        assertEquals(
            R.string.unenroll_report_date_not_reached,
            graduationReportSentence(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("graduation_date_not_reached:2031-06-01"),
                ),
            ).resId,
        )
        assertTrue(strings.contains("has not arrived yet"))
        assertEquals(
            R.string.unenroll_report_date_not_set,
            graduationReportSentence(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("graduation_date_not_set"),
                ),
            ).resId,
        )
        assertTrue(strings.contains("No graduation date"))
    }

    @Test
    fun `the management card keeps the lifecycle evidence via localized resources`() {
        val details = functionBody(screen(), "internal fun OwnerStatusDetails(")
        val strings = stringResources()
        listOf(
            "R.string.device_owner_line_restrictions",
            "R.string.device_owner_line_uninstall_blocked",
            "R.string.device_owner_line_force_stop_blocked",
            "R.string.device_owner_line_suspended_apps",
            "R.string.device_owner_line_hidden_apps",
            "R.string.device_owner_line_focus_allowlist",
            "R.string.device_owner_line_private_dns",
            "R.string.device_owner_line_vpn",
            "R.string.device_owner_line_frp",
            "R.string.device_owner_line_hardening",
            "R.string.device_owner_line_affiliation",
            "R.string.device_owner_line_browser_bundle",
            "R.string.device_owner_line_update_policy",
            "R.string.device_owner_line_last_update_check",
            "R.string.device_owner_technical_show",
        ).forEach { resource ->
            assertTrue("$resource is part of the phone's evidence", details.contains(resource))
        }
        assertFalse(
            "status screen must not render raw ISO_LOCAL_DATE_TIME timestamps",
            codeOnly(screen()).contains("ISO_LOCAL_DATE_TIME"),
        )
        assertTrue(
            "boolean controls render localized blocked/not blocked labels instead of true/false",
            strings.contains("name=\"device_owner_state_blocked\">Blocked<") &&
                strings.contains("name=\"device_owner_state_not_blocked\">Not blocked<"),
        )
        assertEquals(
            R.string.device_owner_state_blocked,
            verifiedBlockedStateRes(confirmedOwner(), setOf("uninstall_block"), blocked = true),
        )
        assertEquals(
            R.string.device_owner_state_not_blocked,
            verifiedBlockedStateRes(confirmedOwner(), setOf("uninstall_block"), blocked = false),
        )
    }

    @Test
    fun `the status and the unenrol question are the kit's cards`() {
        val source = codeOnly(screen())
        val strings = stringResources()
        assertTrue(source.contains("PdCard(title = stringResource(R.string.device_owner_card_title))"))
        assertTrue(source.contains("PdCard(title = stringResource(R.string.unenroll_card_title))"))
        assertTrue(strings.contains("name=\"device_owner_card_title\">Device management<"))
        assertTrue(strings.contains("name=\"unenroll_card_title\">Stopping management<"))
        assertTrue("the management state is a badge, not a sentence that happens to be bold", source.contains("PdStatusBadge("))
    }

    @Test
    fun `the unenrol card says who can do it and where`() {
        val card = functionBody(screen(), "private fun GuardedUnenrollCard(")
        val strings = stringResources()
        assertTrue(card.contains("UnenrollGuard.explanation(decision)"))
        assertTrue("the card says the portal is a path", card.contains("R.string.unenroll_footer_portal"))
        assertTrue("the catalog says the portal is a path", strings.contains("Ask your parent"))
        assertTrue("and that nothing local removes it early", strings.contains("no local removal PIN"))
    }

    @Test
    fun `the local graduation asks before it acts`() {
        val card = functionBody(screen(), "private fun GuardedUnenrollCard(")
        val strings = stringResources()
        assertTrue(
            "the danger control only opens the question",
            card.contains("onClick = { confirming = true }"),
        )
        assertFalse(
            "the action never runs from the button itself",
            card.contains("onClick = onGraduate"),
        )
        assertTrue("the question is a dialog", card.contains("UnenrollConfirmationDialog("))
        val dialog = codeOnly(mainSource("java/com/jeffers/phonediary/screens/UnenrollConfirmation.kt"))
        assertTrue(
            "the dialog uses localized resources for its body and confirm action",
            dialog.contains("R.string.unenroll_dialog_body") && dialog.contains("R.string.unenroll_dialog_confirm"),
        )
        assertTrue(
            "the dialog says what cannot be undone",
            strings.contains("cannot be undone from this phone"),
        )
        assertTrue(
            "and it names the action",
            strings.contains("name=\"unenroll_dialog_confirm\">Finish managing<"),
        )
        assertTrue(
            "the window is hardened like the app's other dialogs",
            dialog.contains("secureDialogProperties()"),
        )
    }

    @Test
    fun `the unenrol card is drawn for an owner or a device admin and not for an unmanaged phone`() {
        val body = functionBody(screen(), "fun DeviceOwnerStatusScreen(")
        assertTrue(
            "the card exists whenever the app holds either role",
            body.contains("status.isConfirmedOwner || status.isDeviceAdmin"),
        )
        assertTrue(
            "the card is a separate call from the evidence list, not the same flag",
            body.contains("GuardedUnenrollCard("),
        )
    }

    @Test
    fun `a partial owner read is not presented as a device admin`() {
        val card = functionBody(screen(), "private fun GuardedUnenrollCard(")
        val strings = stringResources()
        assertTrue(
            "a partial owner read says the phone is still managed",
            card.contains("R.string.unenroll_partial_owner_note") &&
                strings.contains("could not be read completely"),
        )
        assertTrue(
            "and the local action is not offered as available",
            card.contains("status.isOwner ->"),
        )
    }

    @Test
    fun `a device admin reads as an administrator, not as the owner`() {
        val strings = stringResources()
        assertEquals(R.string.device_owner_badge_device_admin, managementBadge(adminOnly()).first)
        assertEquals(R.string.device_owner_status_device_admin, managementTextRes(adminOnly()))
        assertTrue(strings.contains("not as Device Owner"))
        assertEquals(R.string.device_owner_status_managed, managementTextRes(confirmedOwner()))
        assertEquals(R.string.device_owner_badge_managed, managementBadge(confirmedOwner()).first)
    }

    @Test
    fun `only a confirmed owner may release the phone locally`() {
        val day = GraduationGate.Decision.MayGraduate("2026-12-12")
        assertTrue(
            "the owner on the day may release",
            canReleaseLocally(confirmedOwner(), day, busy = false),
        )
        assertFalse(
            "a device admin is not the owner and cannot clear the owner role",
            canReleaseLocally(adminOnly(), day, busy = false),
        )
        assertFalse(
            "a date still ahead is still the parent's decision",
            canReleaseLocally(confirmedOwner(), GraduationGate.Decision.NotYet("2031-06-01"), busy = false),
        )
        assertFalse(
            "an attempt already in flight cannot be doubled",
            canReleaseLocally(confirmedOwner(), day, busy = true),
        )
    }

    private fun confirmedOwner(): DeviceOwnerStatus =
        DeviceOwnerStatus(
            isOwner = true,
            isDeviceAdmin = true,
            restrictions = emptyList(),
            uninstallBlocked = false,
            userControlDisabled = false,
            suspendedPackages = emptyList(),
            hiddenPackages = emptyList(),
            lockTaskPackages = emptyList(),
            privateDns = "",
            vpn = "",
            frpAccounts = 0,
            readState = DeviceOwnerStatusReadState.CONFIRMED_OWNER,
        )

    private fun adminOnly(): DeviceOwnerStatus =
        DeviceOwnerStatus(
            isOwner = false,
            isDeviceAdmin = true,
            restrictions = emptyList(),
            uninstallBlocked = false,
            userControlDisabled = false,
            suspendedPackages = emptyList(),
            hiddenPackages = emptyList(),
            lockTaskPackages = emptyList(),
            privateDns = "",
            vpn = "",
            frpAccounts = 0,
            readState = DeviceOwnerStatusReadState.CONFIRMED_DEVICE_ADMIN,
        )
}
