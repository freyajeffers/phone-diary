package com.jeffers.phonediary.ui

import com.jeffers.phonediary.admin.GraduationGate
import com.jeffers.phonediary.admin.UnenrollReport
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screens.UnenrollGuard
import com.jeffers.phonediary.screens.graduationReportSentence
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
            graduationReportSentence(
                UnenrollReport(
                    authorized = true,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("restore_restrictions"),
                ),
            ).contains("could not be read back"),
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
}
