package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.stringResources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The child's Proof & Privacy card and the credibility fixes around it (W12-02G).
 *
 * There is no Compose test runtime in this repository, so the card's contract is its own
 * source: it draws a PdCard, shows every fact the RPC returns, offers the SAF export as
 * JSON, and never invents a tamper button. The three credibility fixes are checked where
 * they live — strings.xml, the manifest, and DeviceInfo.
 */
class ProofAndPrivacyCardTest {
    private val card = "java/com/jeffers/phonediary/screens/ProofAndPrivacyCard.kt"

    private fun cardBody(): String = functionBody(codeOnly(mainSource(card)), "fun ProofAndPrivacyCard(")

    @Test
    fun `the card is drawn with the kit and shows the proof facts`() {
        val source = codeOnly(mainSource(card))
        assertTrue(source.contains("PdCard(title = \"My proof & privacy\")"))
        val facts = functionBody(source, "private fun ProofFacts(")
        val strings = stringResources()
        listOf(
            "This app matches the version your family approved.",
            "This app does not match the version your family approved.",
        ).forEach { sentence ->
            assertTrue("the card must show: $sentence", facts.contains(sentence))
        }
        mapOf(
            "R.string.proof_security_chip_key" to "Security chip key:",
            "R.string.proof_running_build" to "Running build:",
            "R.string.proof_who_opened_heading" to "Who has opened your records",
            "R.string.proof_pending_deletion" to "scheduled for deletion",
        ).forEach { (key, sentence) ->
            assertTrue("the card must reference $key", facts.contains(key))
            assertTrue("values/strings.xml must contain: $sentence", strings.contains(sentence))
        }
    }

    @Test
    fun `the card fetches from the proof RPC and exports JSON through SAF`() {
        val body = cardBody()
        assertTrue(body.contains("fetchProofSummary(context, enrollment)"))
        assertTrue(body.contains("ActivityResultContracts.CreateDocument(\"application/json\")"))
        assertTrue(body.contains("proof.toJson(enrollment"))
        assertTrue(body.contains("ProofSummary.fileName(enrollment.deviceName"))
        val source = codeOnly(mainSource(card))
        assertTrue("it must call the device-scoped proof summary RPC", source.contains("ProofSummary.RPC"))
        assertFalse("no synthetic tamper action", source.contains("Tamper", ignoreCase = true))
    }

    @Test
    fun `a rekor entry is a real clickable link only when the server returned an index`() {
        val facts = functionBody(codeOnly(mainSource(card)), "private fun ProofFacts(")
        assertTrue(facts.contains("https://search.sigstore.dev/?logIndex="))
        assertTrue(
            facts.contains("R.string.proof_no_public_log") &&
                stringResources().contains("No public log entry yet."),
        )
        assertTrue(facts.contains("if (rekorIndex != null)"))
    }

    @Test
    fun `the child home offers the card after the diary copy card`() {
        // The copy card is on Diary and the proof card on Recorded; the order that matters
        // is the order of the pages, so the strip is what is read.
        val strip = functionBody(codeOnly(mainSource("java/com/jeffers/phonediary/screens/PairedScreen.kt")), "fun PairedScreen(")
        val copy = strip.indexOf("PairedTab.Diary ->")
        val proof = strip.indexOf("PairedTab.Recorded ->")
        assertTrue("the proof card is on the child home", copy >= 0 && proof >= 0)
        assertTrue("and follows the diary copy card", proof > copy)
        val diary = codeOnly(mainSource("java/com/jeffers/phonediary/screens/PairedDiaryTab.kt"))
        val recorded = codeOnly(mainSource("java/com/jeffers/phonediary/screens/PairedRecordedTab.kt"))
        assertTrue(diary.contains("DiaryCopyCard("))
        assertTrue(recorded.contains("ProofAndPrivacyCard("))
    }

    @Test
    fun `the accessibility description no longer denies reading screen text`() {
        val strings = stringResources()
        assertTrue(
            "the disclosure must say what is recorded, including the 2,000-character cap",
            strings.contains("records up to 2,000 characters"),
        )
        assertFalse(
            "the old sentence denied a capability the app has",
            strings.contains("cannot read what is on the screen"),
        )
    }

    @Test
    fun `the manifest states no cleartext and no full backup explicitly`() {
        val manifest = mainSource("AndroidManifest.xml")
        assertTrue(manifest.contains("android:usesCleartextTraffic=\"false\""))
        assertTrue(manifest.contains("android:fullBackupContent=\"false\""))
    }

    @Test
    fun `device info reports the running APK digest`() {
        val info = codeOnly(mainSource("java/com/jeffers/phonediary/device/DeviceInfo.kt"))
        assertTrue(info.contains("ApkDigest.sha256(apk)"))
        assertTrue(info.contains("put(\"apk_sha256\","))
        assertTrue(info.contains("applicationInfo.sourceDir"))
    }
}
