package com.jeffers.phonediary.ui

import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screens.AUDIT_ROWS_PAGE_SIZE
import com.jeffers.phonediary.screens.visibleAuditRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies WCAG 2.2 SC 1.4.4 (Resize Text to 200%) scrollability and reflow contracts across
 * the ten surfaces hardened for compact viewports.
 */
class ScrollableReflowableSurfacesTest {
    @Test
    fun `UpdateAvailableCard bounds height and scrolls vertically`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/update/SelfUpdateUi.kt"))
        val card = functionBody(source, "private fun UpdateAvailableCard(")
        assertTrue("UpdateAvailableCard must bound height", card.contains(".heightIn(max ="))
        assertTrue("UpdateAvailableCard must scroll vertically", card.contains(".verticalScroll(rememberScrollState())"))
    }

    @Test
    fun `BlockActivity declares adjustResize and scrolls combined BlockScreen and BreakGlassFooter`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val start = manifest.indexOf("android:name=\".guard.BlockActivity\"")
        assertTrue("BlockActivity must be declared in AndroidManifest.xml", start >= 0)
        val tag = manifest.substring(start, manifest.indexOf('>', start))
        assertTrue(
            "BlockActivity must declare adjustResize so BreakGlassFooter stays reachable with the keyboard open",
            tag.contains("android:windowSoftInputMode=\"adjustResize\""),
        )

        val activity = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))
        assertTrue(
            "BlockActivity must host BlockScreen and BreakGlassFooter inside an outer verticalScroll",
            activity.contains(".verticalScroll(rememberScrollState())"),
        )
        assertTrue(
            "BlockActivity must signal LocalBlockScreenHostedInScroll to avoid nested scroll crash",
            activity.contains("LocalBlockScreenHostedInScroll provides true"),
        )
    }

    @Test
    fun `QrScanSheet bounds and scrolls its instruction overlay`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/media/QrScanSheet.kt"))
        val sheet = functionBody(source, "fun QrScanSheet(")
        assertTrue("QrScanSheet overlay must have a viewport-safe max height", sheet.contains(".heightIn(max ="))
        assertTrue("QrScanSheet overlay must scroll vertically", sheet.contains(".verticalScroll(rememberScrollState())"))
    }

    @Test
    fun `all five Compose dialogs scroll vertically while preserving SecureDialogWindow`() {
        val errorDialog = codeOnly(mainSource("java/com/jeffers/phonediary/screens/PdErrorDialog.kt"))
        assertTrue(errorDialog.contains(".verticalScroll(rememberScrollState())"))
        assertTrue(errorDialog.contains("SecureDialogWindow()"))
        assertTrue(errorDialog.contains("secureDialogProperties()"))

        val exportDialog =
            functionBody(
                codeOnly(mainSource("java/com/jeffers/phonediary/screens/TransferBackupFlow.kt")),
                "private fun ExportClearDialog(",
            )
        assertTrue(exportDialog.contains(".verticalScroll(rememberScrollState())"))
        assertTrue(exportDialog.contains("SecureDialogWindow()"))
        assertTrue(exportDialog.contains("secureDialogProperties()"))

        val unenrollDialog = codeOnly(mainSource("java/com/jeffers/phonediary/screens/UnenrollConfirmation.kt"))
        assertTrue(unenrollDialog.contains(".verticalScroll(rememberScrollState())"))
        assertTrue(unenrollDialog.contains("SecureDialogWindow()"))
        assertTrue(unenrollDialog.contains("secureDialogProperties()"))

        val diaryCopy = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryCopyCard.kt"))
        val scrollCount = Regex("""\.verticalScroll\(rememberScrollState\(\)\)""").findAll(diaryCopy).count()
        assertEquals("both DiaryCopyCard preview dialogs must scroll vertically", 2, scrollCount)
        assertEquals(
            "both DiaryCopyCard preview dialogs must preserve SecureDialogWindow()",
            2,
            Regex("""SecureDialogWindow\(\)""").findAll(diaryCopy).count(),
        )
    }

    @Test
    fun `GuardOverlayManager wraps overlay in ScrollView with fillViewport and security flags`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/guard/GuardOverlayManager.kt"))
        assertTrue("GuardOverlayManager must wrap LinearLayout in ScrollView", source.contains("ScrollView(context)"))
        assertTrue("ScrollView must set isFillViewport = true", source.contains("isFillViewport = true"))
        assertTrue("ScrollView must preserve filterTouchesWhenObscured", source.contains("filterTouchesWhenObscured = true"))
        assertTrue("Overlay must preserve FLAG_SECURE", source.contains("WindowManager.LayoutParams.FLAG_SECURE"))
        assertTrue("Overlay must preserve default dialer pinning", source.contains("defaultDialerPackage"))
        assertTrue("Overlay must preserve default SMS pinning", source.contains("getDefaultSmsPackage"))
    }

    @Test
    fun `AuditRows removes nested verticalScroll and paginates large lists`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryAuditParts.kt"))
        val rowsBody = functionBody(source, "internal fun AuditRows(")
        assertFalse("AuditRows must not nest a verticalScroll inside PairedTabPage", rowsBody.contains("verticalScroll"))
        assertTrue("AuditRows must offer a Show more button for large queues", rowsBody.contains("Show more"))

        val largeQueue = (1..120).toList()
        assertEquals(AUDIT_ROWS_PAGE_SIZE, visibleAuditRows(largeQueue, AUDIT_ROWS_PAGE_SIZE).size)
        assertEquals(AUDIT_ROWS_PAGE_SIZE * 2, visibleAuditRows(largeQueue, AUDIT_ROWS_PAGE_SIZE * 2).size)
        assertEquals(largeQueue.size, visibleAuditRows(largeQueue, 500).size)
        assertEquals(emptyList<Int>(), visibleAuditRows(largeQueue, 0))
    }

    @Test
    fun `PdEmptyState stacks at 1_5x font scale or narrow width and stays horizontal on standard phone`() {
        assertFalse("360dp phone card at 1.0x font scale stays horizontal", shouldStackEmptyState(1.0f, 280.dp))
        assertFalse("1.49x font scale at 280dp stays horizontal", shouldStackEmptyState(1.49f, 280.dp))
        assertTrue("1.5x font scale stacks vertically", shouldStackEmptyState(1.5f, 280.dp))
        assertTrue("2.0x font scale on 360dp phone stacks vertically", shouldStackEmptyState(2.0f, 360.dp))
        assertTrue("narrow width under threshold stacks vertically at 1.0x", shouldStackEmptyState(1.0f, 240.dp))
    }
}
