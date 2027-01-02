package com.jeffers.phonediary.update

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The update card's contract.
 *
 * Two things are being held here. The first is that a person can check the offer: the card
 * prints the same version, file, size, hash and signer the installer re-checks, in the units
 * the repository prints them in. The second is the shape of the offer itself — a card above
 * the screen with a *Not now*, never a dialog over it — because an update is never a reason a
 * child cannot open the diary.
 */
class SelfUpdateUiTest {
    private fun ui(): String = mainSource("java/com/jeffers/phonediary/update/SelfUpdateUi.kt")

    private fun release(): FdroidRelease =
        FdroidRelease(
            versionCode = 2026120701,
            versionName = "0.22.0",
            fileName = "com.jeffers.phonediary_2026120701.apk",
            sha256 = "ab".repeat(32),
            size = 37_654_442,
            signerDigests = setOf("cd".repeat(32)),
        )

    @Test
    fun `a download is written in the units the repository prints`() {
        assertEquals("512 bytes", updateSizeText(512))
        assertEquals("12.5 kB", updateSizeText(12_500))
        assertEquals("37.7 MB", updateSizeText(37_654_442))
    }

    @Test
    fun `the card names what an installer can check`() {
        val facts = releaseFacts(release())
        assertEquals(5, facts.size)
        assertTrue(facts.toString(), facts.any { it.contains("0.22.0") })
        assertTrue(facts.toString(), facts.any { it.contains("build 2026120701") })
        assertTrue(facts.toString(), facts.any { it.contains("com.jeffers.phonediary_2026120701.apk") })
        assertTrue(facts.toString(), facts.any { it.contains("37.7 MB") })
        assertTrue(facts.toString(), facts.any { it.contains(release().sha256) })
        assertTrue(facts.toString(), facts.any { it.contains(release().signerDigests.first()) })
    }

    @Test
    fun `a phone with no certificate digest simply has one fact fewer`() {
        val facts = releaseFacts(release().copy(signerDigests = emptySet()))
        assertEquals(4, facts.size)
        assertFalse(facts.any { it.startsWith("Signed by") })
    }

    @Test
    fun `the install sentence says which kind of confirmation the phone will show`() {
        assertTrue(installSentence(managed = true).contains("without another confirmation"))
        assertTrue(installSentence(managed = false).contains("normal confirmation screen"))
    }

    @Test
    fun `the update offer is an inline card and never a dialog`() {
        val source = codeOnly(ui())
        assertTrue("the offer is a card above the screen", source.contains("PdCard("))
        assertFalse("a dialog takes the diary away", source.contains("AlertDialog("))
        assertFalse("a bare TextButton skips the floor", Regex("(?<![A-Za-z])TextButton\\(").containsMatchIn(source))
        assertTrue("the card can be left for later", source.contains("PdSecondaryButton(label = \"Not now\""))
        assertTrue("a failure is announced where it stands", source.contains("PdCalloutBox("))
    }

    @Test
    fun `the update card is drawn only for an F-Droid install`() {
        val prompt = functionBody(ui(), "internal fun SelfUpdatePrompt(")
        assertTrue(
            "the composable reads the installer before drawing anything",
            prompt.contains("if (!InstallSource.isFdroidInstallNow(context)) return"),
        )
    }

    @Test
    fun `the update card collapses verification digests behind an expandable toggle by default`() {
        val card = functionBody(codeOnly(ui()), "internal fun UpdateAvailableCard(")
        assertTrue("details start collapsed", card.contains("mutableStateOf(false)"))
        assertTrue("a 48dp TextAction toggles verification details", card.contains("TextAction("))
        assertTrue("the toggle offers to show details", card.contains("Show verification details"))
        assertTrue("and to hide them once open", card.contains("Hide verification details"))
        assertTrue(
            "releaseFacts remain inspectable when expanded",
            card.contains("if (showDetails)") && card.contains("releaseFacts(release)"),
        )
    }
}
