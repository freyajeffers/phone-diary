package com.jeffers.phonediary.sneakernet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a bundle failure says to the person holding the phone.
 *
 * The platform's own message for an unreadable file is "open failed: EACCES", which is not
 * a sentence anyone can act on — and a refusal the app produced already carries better
 * wording than a generic one, so it is passed through rather than replaced.
 */
class SneakernetCopyTest {
    @Test
    fun `a wrong passphrase is named as one`() {
        assertEquals(
            "That passphrase does not open this bundle.",
            SneakernetCopy.sentenceFor(SneakernetFormat.WrongPassphrase()),
        )
    }

    @Test
    fun `a file that is not a bundle keeps its own sentence`() {
        val sentence = "That file is not a Phone Diary bundle."
        assertEquals(sentence, SneakernetCopy.sentenceFor(SneakernetFormat.NotBundle(sentence)))
        assertEquals(sentence, SneakernetCopy.sentenceFor(SneakernetBundle.NotABundle(sentence)))
    }

    @Test
    fun `a refusal explains what would fix it`() {
        val keyChanged = SneakernetCopy.sentenceFor(SneakernetTransfer.PolicyBundleRefused("key_changed"))
        assertTrue(keyChanged.contains("Pair this phone again"))
        assertEquals(
            "This phone already has that policy, or a newer one.",
            SneakernetCopy.sentenceFor(
                SneakernetTransfer.PolicyBundleRefused(SneakernetTransfer.ALREADY_CURRENT),
            ),
        )
        val invalid = SneakernetCopy.sentenceFor(SneakernetTransfer.PolicyBundleRefused("signature_invalid"))
        assertTrue(invalid.contains("did not verify"))
    }

    @Test
    fun `an unreadable file does not show the platform's words`() {
        val sentence = SneakernetCopy.sentenceFor(java.io.IOException("open failed: EACCES"))
        assertTrue(sentence, sentence.contains("could not be read"))
        assertTrue(sentence, !sentence.contains("EACCES"))
    }

    @Test
    fun `a policy for another child is refused as such`() {
        val otherFamily = SneakernetCopy.sentenceFor(SneakernetTransfer.PolicyBundleRefused(SneakernetPolicy.OTHER_FAMILY))
        assertTrue(otherFamily.contains("different family"))
    }
}
