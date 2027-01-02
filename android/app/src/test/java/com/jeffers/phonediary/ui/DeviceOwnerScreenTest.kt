package com.jeffers.phonediary.ui

import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.admin.GraduationGate
import com.jeffers.phonediary.admin.UnenrollReport
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screens.GraduationNotice
import com.jeffers.phonediary.screens.UnenrollGuard
import com.jeffers.phonediary.screens.canReleaseLocally
import com.jeffers.phonediary.screens.graduationReportSentence
import com.jeffers.phonediary.screens.managementBadge
import com.jeffers.phonediary.screens.managementText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
        assertTrue(
            "the promise is the whole point: on the day, no parent's signature is required",
            UnenrollGuard.availableLocally(GraduationGate.Decision.MayGraduate("2026-12-12")),
        )
        assertTrue(
            "and the card says so in the words she needs",
            UnenrollGuard
                .explanation(GraduationGate.Decision.MayGraduate("2026-12-12"))
                .contains("without asking anyone"),
        )
        assertTrue(
            "a date still ahead is named, so the question has an answer",
            UnenrollGuard.explanation(notYet("2031-06-01")).contains("2031-06-01"),
        )
    }

    @Test
    fun `the graduation answers are sentences, not error states`() {
        assertTrue(
            graduationReportSentence(
                UnenrollReport(authorized = true, ownerCleared = true, restoredSystemApps = 0, errors = emptyList()),
            ).contains("no longer managed"),
        )
        assertTrue(
            "a teardown that failed before the owner release did not release the phone",
            graduationReportSentence(
                UnenrollReport(
                    authorized = true,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("restore_restrictions:boom"),
                ),
            ).contains("still managed"),
        )
        assertFalse(
            "and it must not claim a release",
            graduationReportSentence(
                UnenrollReport(
                    authorized = true,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("restore_restrictions:boom"),
                ),
            ).contains("no longer managed"),
        )
        assertTrue(
            "a system refusal of the final removal is named as a refusal",
            graduationReportSentence(
                UnenrollReport(
                    authorized = true,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("clear_device_owner:SecurityException", "clear_device_owner_rejected"),
                ),
            ).contains("refused"),
        )
        assertTrue(
            graduationReportSentence(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("graduation_date_not_reached:2031-06-01"),
                ),
            ).contains("has not arrived yet"),
        )
        assertTrue(
            graduationReportSentence(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("graduation_date_not_set"),
                ),
            ).contains("No graduation date"),
        )
    }

    @Test
    fun `graduation notices carry explicit tones and never leak raw error lists`() {
        val ok =
            GraduationNotice.from(
                UnenrollReport(authorized = true, ownerCleared = true, restoredSystemApps = 0, errors = emptyList()),
            )
        assertEquals(PdBadgeTone.Ok, ok.tone)

        val partial =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = true,
                    restoredSystemApps = 0,
                    errors = listOf("erase_enrollment:io_boom"),
                ),
            )
        assertEquals(PdBadgeTone.Warn, partial.tone)
        assertFalse(partial.sentence.contains("erase_enrollment:io_boom"))

        val notYet =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("graduation_date_not_reached:2031-06-01"),
                ),
            )
        assertEquals(PdBadgeTone.Warn, notYet.tone)

        val notSet =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("graduation_date_not_set"),
                ),
            )
        assertEquals(PdBadgeTone.Warn, notSet.tone)

        val failed =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = true,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("restore_restrictions:boom"),
                ),
            )
        assertEquals(PdBadgeTone.Bad, failed.tone)
        assertFalse(failed.sentence.contains("restore_restrictions:boom"))

        val genericFailure =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("internal_error_code"),
                ),
            )
        assertEquals(PdBadgeTone.Bad, genericFailure.tone)
        assertFalse(genericFailure.sentence.contains("internal_error_code"))

        val updateFn = functionBody(codeOnly(screen()), "private fun formatUpdateStatus(")
        assertFalse("formatUpdateStatus must not expose raw status.detail", updateFn.contains("status.detail"))
    }

    @Test
    fun `the management card keeps the lifecycle evidence`() {
        val details = functionBody(screen(), "internal fun OwnerStatusDetails(")
        listOf(
            "Active restrictions",
            "Phone Diary uninstall blocked",
            "Suspended apps",
            "Hidden apps",
            "Focus allowlist",
            "Private DNS",
            "Always-on VPN",
            "Factory reset protection accounts",
            "Hardening profile",
            "Affiliation",
            "Browser managed bundle",
            "Android update policy",
            "Last update check",
        ).forEach { fact -> assertTrue("$fact is part of the phone's evidence", details.contains(fact)) }
    }

    @Test
    fun `the status and the unenrol question are the kit's cards`() {
        val source = codeOnly(screen())
        assertTrue(source.contains("PdCard(title = \"Device management\")"))
        assertTrue(source.contains("PdCard(title = \"Stopping management\")"))
        assertTrue("the management state is a badge, not a sentence that happens to be bold", source.contains("PdStatusBadge("))
    }

    @Test
    fun `the unenrol card says who can do it and where`() {
        val card = functionBody(screen(), "private fun GuardedUnenrollCard(")
        assertTrue(card.contains("UnenrollGuard.explanation(decision)"))
        assertTrue("the card says the portal is a path", card.contains("your parent"))
        assertTrue("and that nothing local removes it early", UnenrollGuard.EXPLANATION.contains("no local removal PIN"))
    }

    @Test
    fun `the local graduation asks before it acts`() {
        val card = functionBody(screen(), "private fun GuardedUnenrollCard(")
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
            "the dialog says what cannot be undone",
            dialog.contains("cannot be undone from") && dialog.contains("this phone"),
        )
        assertTrue(
            "and it names the action",
            dialog.contains("Finish managing"),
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
        assertTrue(
            "a partial owner read says the phone is still managed",
            card.contains("could not be read completely"),
        )
        assertTrue(
            "and the local action is not offered as available",
            card.contains("status.isOwner ->"),
        )
    }

    @Test
    fun `a device admin reads as an administrator, not as the owner`() {
        assertEquals("device admin", managementBadge(adminOnly()).first)
        assertTrue(managementText(adminOnly()).contains("not as Device Owner"))
        assertFalse(
            "an owner is not described as an administrator",
            managementText(confirmedOwner()).contains("not as Device Owner"),
        )
        assertEquals("managed", managementBadge(confirmedOwner()).first)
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
