package com.jeffers.phonediary

import com.jeffers.phonediary.consent.ConsentSyncResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
