package com.jeffers.phonediary.ui

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screens.UnenrollGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The device-management surface's two promises, read out of its own source.
 *
 * The first is that the evidence it shows is still there: the v0.5.8 lifecycle status is a
 * list of checks a parent can point at when a rule does not land, and moving the screen onto
 * the kit's cards must not quietly drop one. The second is that this phone cannot unenrol
 * itself — the control is drawn, pinned off, and the file never reaches for the unenroller,
 * because the only path is the portal's signed, device-bound command.
 */
class DeviceOwnerScreenTest {
    private fun screen(): String = mainSource("java/com/jeffers/phonediary/screens/DeviceOwnerStatusScreen.kt")

    @Test
    fun `this phone cannot unenrol itself`() {
        assertFalse(
            "a managed phone that could unenrol itself would have no management at all",
            UnenrollGuard.AVAILABLE_LOCALLY,
        )
        val source = codeOnly(screen())
        assertFalse(
            "the screen must not call the unenroller: that path belongs to the portal's command",
            source.contains("Unenroller"),
        )
        assertTrue("the question is answered where it is asked", source.contains("PdDangerButton("))
        assertTrue(
            "the control is pinned to the guard rather than to a state a later change could flip",
            source.contains("enabled = UnenrollGuard.AVAILABLE_LOCALLY"),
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
        assertTrue(card.contains("UnenrollGuard.EXPLANATION"))
        assertTrue("the card says the portal is the only path", card.contains("portal"))
        assertTrue("and that nothing local removes it", UnenrollGuard.EXPLANATION.contains("no local removal PIN"))
    }
}
