package com.jeffers.phonediary.ui

import com.jeffers.phonediary.admin.UnenrollReport
import com.jeffers.phonediary.screens.GraduationNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UiAsyncPrimitivesTest {
    @Test
    fun `UiAsyncState exposes loading and data helpers accurately`() {
        val loading: UiAsyncState<String> = UiAsyncState.Loading
        assertTrue(loading.isLoading)
        assertNull(loading.dataOrNull())

        val empty: UiAsyncState<String> = UiAsyncState.Empty
        assertFalse(empty.isLoading)
        assertNull(empty.dataOrNull())

        val content: UiAsyncState<String> = UiAsyncState.Content("ready")
        assertFalse(content.isLoading)
        assertEquals("ready", content.dataOrNull())

        val error: UiAsyncState<String> = UiAsyncState.Error("Could not load.")
        assertFalse(error.isLoading)
        assertNull(error.dataOrNull())
        assertEquals(PdBadgeTone.Bad, (error as UiAsyncState.Error).tone)
    }

    @Test
    fun `GraduationNotice assigns explicit Ok, Warn, and Bad tones and hides raw error tokens`() {
        val success =
            GraduationNotice.from(
                UnenrollReport(authorized = true, ownerCleared = true, restoredSystemApps = 0, errors = emptyList()),
            )
        assertEquals(PdBadgeTone.Ok, success.tone)
        assertTrue(success.sentence.contains("no longer managed"))

        val partial =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = true,
                    restoredSystemApps = 0,
                    errors = listOf("enrollment_wipe_failed_raw"),
                ),
            )
        assertEquals(PdBadgeTone.Warn, partial.tone)
        assertFalse(partial.sentence.contains("enrollment_wipe_failed_raw"))

        val notYet =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("graduation_date_not_reached:2030-01-01"),
                ),
            )
        assertEquals(PdBadgeTone.Warn, notYet.tone)
        assertFalse(notYet.sentence.contains("graduation_date_not_reached"))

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
        assertFalse(notSet.sentence.contains("graduation_date_not_set"))

        val rejected =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = true,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("clear_device_owner_rejected"),
                ),
            )
        assertEquals(PdBadgeTone.Bad, rejected.tone)
        assertFalse(rejected.sentence.contains("clear_device_owner_rejected"))

        val teardownFailed =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = true,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("suspend_restore_failed_raw"),
                ),
            )
        assertEquals(PdBadgeTone.Bad, teardownFailed.tone)
        assertFalse(teardownFailed.sentence.contains("suspend_restore_failed_raw"))

        val genericFailed =
            GraduationNotice.from(
                UnenrollReport(
                    authorized = false,
                    ownerCleared = false,
                    restoredSystemApps = 0,
                    errors = listOf("internal_rpc_500"),
                ),
            )
        assertEquals(PdBadgeTone.Bad, genericFailed.tone)
        assertFalse(genericFailed.sentence.contains("internal_rpc_500"))
    }

    @Test
    fun `migrated screens preserve state persistence, preview privacy, MIME types, and break-glass controls`() {
        val onboarding = readSource("app/src/main/java/com/jeffers/phonediary/screens/OnboardingScreen.kt")
        assertTrue(onboarding.contains("var consented by rememberSaveable"))
        assertTrue(onboarding.contains("var showTransfer by rememberSaveable"))
        assertTrue(onboarding.contains("var scanning by rememberSaveable"))

        val diaryCopy = readSource("app/src/main/java/com/jeffers/phonediary/screens/DiaryCopyCard.kt")
        assertFalse(diaryCopy.contains("previews!!.packageName"))
        assertTrue(diaryCopy.contains("R.string.screen_preview_close"))
        assertTrue(diaryCopy.contains("AsyncActionButton("))

        val auditExport = readSource("app/src/main/java/com/jeffers/phonediary/screens/DiaryAuditExportSection.kt")
        assertTrue(auditExport.contains("CreateDocument(\"application/json\")"))
        assertTrue(auditExport.contains("CreateDocument(\"text/plain\")"))
        assertTrue(auditExport.contains("AsyncActionButton("))

        val breakGlass = readSource("feature-guard/src/main/java/com/jeffers/phonediary/guard/BreakGlassEntry.kt")
        assertTrue(breakGlass.contains("var open by rememberSaveable"))
        assertTrue(breakGlass.contains("R.string.break_glass_cancel"))

        val blockActivity = readSource("feature-guard/src/main/java/com/jeffers/phonediary/guard/BlockActivity.kt")
        assertTrue(blockActivity.contains("LocalBlockScreenFooter provides"))
    }

    private fun readSource(relativeToAndroid: String): String {
        val direct = File(relativeToAndroid)
        if (direct.exists()) return direct.readText()
        val fromApp = File("..", relativeToAndroid)
        if (fromApp.exists()) return fromApp.readText()
        error("Could not locate source file: $relativeToAndroid")
    }
}
