package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-level contracts for async loading/error states, busy export guards, MIME types,
 * raw error redaction, rotation-safe state, and break-glass controls.
 */
class AsyncStatesAndControlsContractTest {
    @Test
    fun `ConsentAccessSection models explicit loading, loaded, empty, and error states with Retry`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"))
        assertTrue(source.contains("sealed interface ConsentRowsState"))
        assertTrue(source.contains("data object Loading : ConsentRowsState"))
        assertTrue(source.contains("data class Loaded("))
        assertTrue(source.contains("data object Empty : ConsentRowsState"))
        assertTrue(source.contains("data class Error("))
        assertTrue(source.contains("mutableStateOf<ConsentRowsState>(ConsentRowsState.Loading)"))
        assertTrue(source.contains("CalmSkeleton("))
        assertTrue(source.contains("label = \"Retry\""))
    }

    @Test
    fun `ProofAndPrivacyCard uses CalmSkeleton, Retry, busy export guard, and plain errors`() {
        val body =
            sourceFunction(
                "java/com/jeffers/phonediary/screens/ProofAndPrivacyCard.kt",
                "fun ProofAndPrivacyCard(",
            )
        assertTrue(body.contains("CalmSkeleton("))
        assertTrue(body.contains("PdCalloutBox("))
        assertTrue(body.contains("label = \"Retry\""))
        assertTrue(body.contains("enabled = !exporting"))
        assertTrue(body.contains("loading = exporting"))
        assertFalse("ProofAndPrivacyCard must not interpolate Throwable.message", body.contains("it.message"))
    }

    @Test
    fun `DiaryCopyCard guards exports, hides raw packageName, and labels preview dismiss as Close`() {
        val body =
            sourceFunction(
                "java/com/jeffers/phonediary/screens/DiaryCopyCard.kt",
                "internal fun DiaryCopyCard(",
            )
        assertTrue(body.contains("enabled = !exporting"))
        assertTrue(body.contains("loading = exporting"))
        assertFalse("DiaryCopyCard must not interpolate Throwable.message", body.contains("it.message"))
        assertFalse("Preview trigger must not show raw packageName", body.contains("previews!!.packageName"))
        assertTrue(body.contains("stringResource(R.string.screen_preview_close)"))
    }

    @Test
    fun `DiaryAuditExportSection uses separate JSON and text launchers, busy guards, and plain errors`() {
        val body =
            sourceFunction(
                "java/com/jeffers/phonediary/screens/DiaryAuditExportSection.kt",
                "internal fun AuditExport(",
            )
        assertTrue(body.contains("ActivityResultContracts.CreateDocument(\"application/json\")"))
        assertTrue(body.contains("ActivityResultContracts.CreateDocument(\"text/plain\")"))
        assertTrue(body.contains("enabled = busyFormat == null"))
        assertTrue(body.contains("loading = busyFormat == AuditFormat.Json"))
        assertTrue(body.contains("loading = busyFormat == AuditFormat.Text"))
        assertFalse("DiaryAuditExportSection must not interpolate error.message", body.contains("error.message"))
    }

    @Test
    fun `DiaryAuditCard never leaks raw exception message`() {
        val body =
            sourceFunction(
                "java/com/jeffers/phonediary/screens/DiaryAuditCard.kt",
                "internal fun DiaryAuditCard(",
            )
        assertFalse("DiaryAuditCard must not expose it.message", body.contains("it.message"))
    }

    @Test
    fun `TextAction supports enabled state and SneakernetSection disables policy load when not ready`() {
        val textAction =
            sourceFunction(
                "java/com/jeffers/phonediary/ui/OnboardingAccessibility.kt",
                "fun TextAction(",
            )
        assertTrue(textAction.contains("enabled = enabled"))
        val sneakernet =
            sourceFunction(
                "java/com/jeffers/phonediary/screens/SneakernetSection.kt",
                "fun SneakernetSection(",
            )
        assertTrue(sneakernet.contains("enabled = ready"))
        assertFalse(
            "SneakernetSection should not silently ignore taps with if (ready)",
            sneakernet.contains("if (ready)"),
        )
    }

    @Test
    fun `OnboardingScreen preserves consented, showTransfer, and scanning across rotation`() {
        val body =
            sourceFunction(
                "java/com/jeffers/phonediary/screens/OnboardingScreen.kt",
                "fun OnboardingScreen(",
            )
        assertTrue(body.contains("var consented by rememberSaveable { mutableStateOf(false) }"))
        assertTrue(body.contains("var showTransfer by rememberSaveable { mutableStateOf(false) }"))
        assertTrue(body.contains("var scanning by rememberSaveable { mutableStateOf(false) }"))
    }

    @Test
    fun `BreakGlassFooter is collapsible and saveable inside a keyboard-aware scrollable BlockActivity`() {
        val footer =
            sourceFunction(
                "java/com/jeffers/phonediary/guard/BreakGlassEntry.kt",
                "fun BreakGlassFooter(",
            )
        assertTrue(footer.contains("var open by rememberSaveable { mutableStateOf(false) }"))
        assertTrue(footer.contains("R.string.break_glass_cancel"))
        assertTrue(footer.contains("open = false"))

        val activity = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))
        assertTrue(activity.contains("verticalScroll(rememberScrollState())"))

        val manifest = mainSource("AndroidManifest.xml")
        val blockStart = manifest.indexOf("android:name=\".guard.BlockActivity\"")
        assertTrue(blockStart >= 0)
        val blockTag = manifest.substring(blockStart, manifest.indexOf('>', blockStart))
        assertTrue(blockTag.contains("android:windowSoftInputMode=\"adjustResize\""))
    }

    private fun sourceFunction(
        relativePath: String,
        signature: String,
    ): String = functionBody(codeOnly(mainSource(relativePath)), signature)
}
