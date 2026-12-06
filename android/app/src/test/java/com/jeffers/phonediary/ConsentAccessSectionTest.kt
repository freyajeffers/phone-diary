package com.jeffers.phonediary

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.consent.ConsentSyncResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ConsentAccessSectionTest {
    @Test
    fun `a recorded category clears the action feedback`() {
        assertNull(
            consentSyncFeedback(
                category = "usage",
                result =
                    Result.success(
                        ConsentSyncResult(
                            recorded = listOf("usage"),
                            pendingPermission = emptyList(),
                            skippedOptIn = emptyList(),
                        ),
                    ),
            ),
        )
    }

    @Test
    fun `a failed category sync is visible instead of being swallowed`() {
        assertEquals(
            "Phone Diary could not enable this category. Check the connection and try again.",
            consentSyncFeedback(
                category = "usage",
                result = Result.failure(IOException("network unavailable")),
            ),
        )
    }

    @Test
    fun `a global disclosure block explains why enabling did nothing`() {
        assertEquals(
            "Accept the phone's collection disclosure before enabling categories.",
            consentSyncFeedback(
                category = "usage",
                result =
                    Result.success(
                        ConsentSyncResult(
                            recorded = emptyList(),
                            pendingPermission = emptyList(),
                            skippedOptIn = emptyList(),
                            blockedByGlobalConsent = true,
                        ),
                    ),
            ),
        )
    }

    @Test
    fun `a pending native permission tells the user what remains`() {
        assertEquals(
            "Android access is still required before this category can be enabled.",
            consentSyncFeedback(
                category = "usage",
                result =
                    Result.success(
                        ConsentSyncResult(
                            recorded = emptyList(),
                            pendingPermission = listOf("usage"),
                            skippedOptIn = emptyList(),
                        ),
                    ),
            ),
        )
    }

    @Test
    fun `global disclosure card appears only before disclosure acceptance`() {
        assertEquals(true, shouldShowGlobalConsentCard(globalConsentAccepted = false))
        assertEquals(false, shouldShowGlobalConsentCard(globalConsentAccepted = true))
    }

    @Test
    fun `enabled consent has no revocation action`() {
        assertEquals(
            emptyList<String>(),
            consentActionLabels(
                serverEnabled = true,
                optedIn = true,
                capabilityState = "granted",
            ),
        )
    }

    @Test
    fun `missing consent exposes only the forward action`() {
        assertEquals(
            listOf("Enable collection"),
            consentActionLabels(
                serverEnabled = false,
                optedIn = false,
                capabilityState = "granted",
            ),
        )
        assertEquals(
            listOf("Allow in Android"),
            consentActionLabels(
                serverEnabled = false,
                optedIn = true,
                capabilityState = "denied",
            ),
        )
    }

    @Test
    fun `the collection screen offers no way to take consent back`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"))
        assertFalse(
            "v0.5.6 consent is one-way: the screen must not offer a control that turns it off",
            source.contains("Turn off"),
        )
        assertFalse(
            "the disclosure is stored as accepted or not at all from this screen",
            source.contains("setGlobalConsentAccepted(false"),
        )
        assertTrue(
            "every category action comes from the forward-only list",
            source.contains("consentActionLabels("),
        )
    }

    @Test
    fun `the consent store cannot be asked to write a false`() {
        val store =
            functionBody(
                mainSource("java/com/jeffers/phonediary/consent/ConsentCoordinator.kt"),
                "fun setCategoryOptedIn(",
            )
        assertTrue(
            "setCategoryOptedIn writes true unconditionally; a parameter here would let a screen revoke",
            store.contains("putBoolean(categoryKey(category), true)"),
        )
    }

    @Test
    fun `each collection category is one spoken sentence with a floor under its action`() {
        val source = mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt")
        assertTrue(
            "the section title must be a heading",
            source.contains("SectionHeading(text = \"Collection access\")"),
        )
        assertTrue(
            "a category's name, what it records and where it stands are one sentence",
            source.contains("title = row.label") &&
                source.contains("body = row.description") &&
                source.contains("status = statusText(row)"),
        )
        // The row is a consent card now, and the card is where the sentence is built and the
        // action is put on the floor.
        assertTrue("the collection rows are consent cards", source.contains("PdConsentCard("))
        val card =
            functionBody(
                mainSource("java/com/jeffers/phonediary/ui/PhoneDiaryComponents.kt"),
                "fun PdConsentCard(",
            )
        assertTrue(
            "the card speaks the three strings it is given as one sentence",
            card.contains("summarySpeech(title, body, status)"),
        )
        assertTrue(
            "the disclosure card's action is the same 48dp control as everywhere else",
            source.contains("PrimaryAction("),
        )
        assertFalse(
            "a bare Button skips the 48dp floor; the section uses PrimaryAction",
            Regex("(?<![A-Za-z])Button\\(").containsMatchIn(source),
        )
    }
}
