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
    fun `an unavailable capability has no action that can only fail`() {
        assertEquals(
            emptyList<String>(),
            consentActionLabels(
                serverEnabled = false,
                optedIn = false,
                capabilityState = "unavailable",
            ),
        )
    }

    @Test
    fun `call log runtime access is platform state and remains separate from consent`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"))
        assertTrue(source.contains("Manifest.permission.READ_CALL_LOG"))
        assertTrue(source.contains("val callLogState"))
        assertTrue(source.contains("permissionLauncher.launch(missing)"))
        val request = source.indexOf("launchPermission(missing.toTypedArray())")
        val optIn = source.indexOf("preferences.setCategoryOptedIn(category, source = \"settings\")")
        assertTrue("the runtime request must occur before the opt-in write", request >= 0 && request < optIn)
        assertTrue(source.contains("val request = runCatching { launchPermission(missing.toTypedArray()) }"))
    }

    @Test
    fun `a category can be stopped on the phone and the disclosure still cannot be taken back`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"))
        // The row was split out of the section, so the stop is wired in two places: the
        // section hands the decision down, and the row renders it as the quiet action.
        assertTrue(
            "R10-ADV8-02: consent that cannot be withdrawn is not consent — the row offers a stop",
            source.contains("onStop = { stopLocally(row.category) }"),
        )
        assertTrue(
            "and the stop is drawn as a second, local action rather than the forward one",
            source.contains("TextAction(label = LOCAL_STOP_LABEL, onClick = onStop)"),
        )
        assertTrue(
            "the stop is offered through the pure decision, not a second inline condition",
            source.contains("localStopOffered(row.optedIn)"),
        )
        assertFalse(
            "the disclosure itself is still accepted once: there is no un-accept",
            source.contains("setGlobalConsentAccepted(false"),
        )
        assertTrue(
            "the forward action still comes from the forward-only list",
            source.contains("consentActionLabels("),
        )
    }

    @Test
    fun `a local stop writes the opt-in off rather than only the server's record`() {
        val store =
            functionBody(
                mainSource("java/com/jeffers/phonediary/consent/ConsentCoordinator.kt"),
                "fun setCategoryOptedIn(",
            )
        assertTrue(
            "the local opt-in is what CollectionGate reads, so a stop has to write false there",
            store.contains("putBoolean(categoryKey(category), optedIn)"),
        )
        val revoke =
            functionBody(
                mainSource("java/com/jeffers/phonediary/consent/ConsentCoordinator.kt"),
                "fun revoke(",
            )
        assertTrue(
            "a stop that skipped the local opt-in would leave the collectors reading",
            revoke.contains("optedIn = false"),
        )
        assertTrue("and it leaves a receipt", revoke.contains("CONSENT_REVOKED"))
    }

    @Test
    fun `a local stop is offered only where there is something to stop`() {
        assertTrue(localStopOffered(optedIn = true))
        assertFalse(localStopOffered(optedIn = false))
        assertTrue(
            "the notice says both halves: stopped here, unchanged on the family's record",
            LOCAL_STOP_NOTICE.contains("stopped on this phone") &&
                LOCAL_STOP_NOTICE.contains("family's record"),
        )
    }

    @Test
    fun `each collection category is one spoken sentence with a floor under its action`() {
        val source = mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt")
        assertTrue(
            "the section title must be a heading",
            source.contains("SectionHeading(text = stringResource(R.string.consent_access_heading))") &&
                stringResources().contains("<string name=\"consent_access_heading\">Collection access</string>"),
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
        assertFalse(
            "a bare Button skips the 48dp floor; the section uses the kit's card, which owns one",
            Regex("(?<![A-Za-z])Button\\(").containsMatchIn(source),
        )
    }

    @Test
    fun `the disclosure gate is the same consent card as a category`() {
        val source = mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt")
        val gate = functionBody(source, "private fun GlobalConsentCard(")

        assertTrue(
            "v0.5.4's disclosure-acceptance card is the kit's consent card, 56dp and one sentence",
            gate.contains("PdConsentCard("),
        )
        assertTrue(
            "the acceptance is a label on the card's one forward action, never a switch",
            gate.contains("actionLabel ="),
        )
        assertFalse(
            "the gate is not a hand-rolled card with its own corner radius and container",
            Regex("(?<![A-Za-z])Surface\\(").containsMatchIn(gate),
        )
        assertFalse("no toggle can take the disclosure back", gate.contains("Switch("))
        assertFalse("no checkbox can take the disclosure back", gate.contains("Checkbox("))
        assertEquals(
            "one card drawing for the gate and for every category",
            2,
            Regex("\\bPdConsentCard\\(").findAll(source).count(),
        )
    }

    @Test
    fun `feedback is drawn in the tone it carries and announced`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"))

        assertTrue(
            "an answer to an action is the kit's callout, in the tone the answer carries",
            source.contains("PdCalloutBox(sentence = notice.sentence, tone = notice.tone, announce = true)"),
        )
        assertFalse(
            "a red paragraph was the unannounced version of the same sentence",
            source.contains("color = MaterialTheme.colorScheme.error"),
        )
    }

    @Test
    fun `the file system category says metadata only, and that contents are never read`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"))
        val row =
            source
                .substringAfter("ConsentPreferences.CATEGORY_FILE_SYSTEM to", "")
                .substringBefore(")\n    )")
                // The sentence is written as concatenated literals; glue them so a phrase
                // that wraps across a line break is still one phrase to match.
                .replace(Regex("\"\\s*\\+\\s*\""), "")

        // Both halves of the promise have to be in the sentence a child reads: what is
        // collected, and the boundary she is trusting. An inventory of names without the
        // second half reads like a reader of contents.
        listOf("names", "paths", "sizes", "types", "modification times").forEach { fact ->
            assertTrue("the file details row must name $fact", row.contains(fact))
        }
        // The wider scope is stated where the child consents to it, not only in the parent
        // portal: she is agreeing to the roots the all-files grant opens.
        listOf("shared storage", "Downloads", "Documents", "media collections").forEach { root ->
            assertTrue("the file details row must name $root", row.contains(root))
        }
        assertTrue(
            "and it must say the contents are not read or sent",
            row.contains("contents are never read or sent"),
        )
        // No hash is promised because none is produced: hashing a file means reading it,
        // and the inventory reads metadata only (FileInventory.Entry has no digest field).
        assertFalse("the row must not promise a hash the inventory does not produce", row.contains("hash"))
    }

    @Test
    fun `all consent categories have labels and capability setting names`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"))
        val labelsBlock =
            source
                .substringAfter("private val CONSENT_LABELS =", "")
                .substringBefore("fun ConsentAccessSection(")
        listOf(
            "usage",
            "screen",
            "notifications",
            "notification_text",
            "location",
            "location_coarse",
            "location_precise",
            "screen_text",
            "ConsentPreferences.CATEGORY_SMS_METADATA",
            "ConsentPreferences.CATEGORY_SMS_TEXT",
            "ConsentPreferences.CATEGORY_FILE_SYSTEM",
        ).forEach { key ->
            assertTrue("CONSENT_LABELS must describe $key", labelsBlock.contains(key))
        }
        assertTrue("call_log uses its first-class category constant", source.contains("ConsentPreferences.CATEGORY_CALL_LOG"))
        assertTrue("call_log uses localized string resources", source.contains("R.string.consent_call_log_label"))

        val settingNames = functionBody(source, "private fun capabilitySettingName(")
        listOf("usage_access", "accessibility", "notification_access", "location", "call_log", "sms", "file_system")
            .forEach { capability ->
                assertTrue("capabilitySettingName must name $capability", settingNames.contains("\"$capability\""))
            }
    }

    @Test
    fun `SMS consent copy separates envelope metadata from more sensitive body content`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"))
        val metadata =
            source
                .substringAfter(
                    "ConsentPreferences.CATEGORY_SMS_METADATA to",
                ).substringBefore("ConsentPreferences.CATEGORY_SMS_TEXT to")
                .lowercase()
        val text =
            source
                .substringAfter(
                    "ConsentPreferences.CATEGORY_SMS_TEXT to",
                ).substringBefore("ConsentPreferences.CATEGORY_FILE_SYSTEM to")
                .lowercase()

        listOf("sender", "recipient", "timestamps", "normalized address", "thread id").forEach { fact ->
            assertTrue("metadata disclosure must name $fact", metadata.contains(fact))
        }
        assertTrue("metadata disclosure must exclude message body content", metadata.contains("message body content is not included"))
        assertTrue("body disclosure must name message body content", text.contains("message body content"))
        assertTrue("body disclosure must identify its greater sensitivity", text.contains("more sensitive"))
    }

    @Test
    fun `settings launches go through ConsentSettingsLauncher rather than a bare action intent`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"))

        assertTrue(
            "all-files access requires a package: URI and fallback via ConsentSettingsLauncher",
            source.contains("ConsentSettingsLauncher.open(context, category, plan.settingsAction)"),
        )
        assertFalse(
            "a bare Intent(settingsActionFor(...)) crashes with ActivityNotFoundException on Android 11+",
            source.contains("Intent(StoragePermissions.settingsActionFor("),
        )
    }
}
