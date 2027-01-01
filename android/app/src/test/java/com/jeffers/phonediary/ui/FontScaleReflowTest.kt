package com.jeffers.phonediary.ui

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.DiaryAudit
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.guard.BlockCause
import com.jeffers.phonediary.guard.BlockScreen
import com.jeffers.phonediary.guard.BlockScreenState
import com.jeffers.phonediary.guard.BreakGlassEntry
import com.jeffers.phonediary.guard.BreakGlassFooter
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screens.AUDIT_PAGE_SIZE
import com.jeffers.phonediary.screens.AuditRows
import com.jeffers.phonediary.screens.PairedTabPage
import com.jeffers.phonediary.screens.PdErrorDialog
import com.jeffers.phonediary.update.FdroidRelease
import com.jeffers.phonediary.update.UpdateAvailableCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies WCAG 2.2 SC 1.4.4 (Resize Text up to 200%) scrollability, keyboard reflow,
 * pagination, and responsive stacking across all nine Android surfaces.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h640dp-mdpi")
class FontScaleReflowTest {
    @get:Rule
    val compose = createComposeRule()

    @Before
    fun grantOverlayPermission() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(application).grantPermissions(android.Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    @Test
    fun `SelfUpdatePrompt card scrolls at 200 percent font scale so both actions remain clickable`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val release =
            FdroidRelease(
                versionCode = 2026120701,
                versionName = "0.22.0",
                fileName = "com.jeffers.phonediary_2026120701.apk",
                sha256 = "ab".repeat(32),
                size = 37_654_442,
                signerDigests = setOf("cd".repeat(32)),
            )
        var installed = 0
        var dismissed = 0

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    Column(modifier = Modifier.fillMaxSize()) {
                        UpdateAvailableCard(
                            context = context,
                            release = release,
                            onDismiss = { dismissed++ },
                            onInstall = { installed++ },
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("Update now").performScrollTo().performClick()
        compose.onNodeWithText("Not now").performScrollTo().performClick()
        assertEquals(1, installed)
        assertEquals(1, dismissed)
    }

    @Test
    fun `BlockActivity manifest enables adjustResize and combined layout scrolls when BreakGlassFooter opens`() {
        val manifest = mainSource("AndroidManifest.xml")
        val blockActivityTag =
            manifest
                .substringAfter("android:name=\".guard.BlockActivity\"")
                .substringBefore("/>")
        assertTrue(
            "BlockActivity must declare android:windowSoftInputMode=\"adjustResize\"",
            blockActivityTag.contains("android:windowSoftInputMode=\"adjustResize\""),
        )

        val activityCode = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))
        assertTrue(
            "BlockActivity must wrap BlockScreen and BreakGlassFooter in a verticalScroll container",
            activityCode.contains("verticalScroll(rememberScrollState())"),
        )

        val context = ApplicationProvider.getApplicationContext<Context>()
        val entry = BreakGlassEntry(context, CoroutineScope(SupervisorJob() + Dispatchers.Main)) {}
        val blockState =
            BlockScreenState(
                packageName = "com.example.browser",
                appLabel = "Browser",
                cause = BlockCause.DAILY_LIMIT,
                budgetSeconds = 1_800,
                usedSeconds = 1_800,
                enrolled = true,
            )

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    // Simulate keyboard-reduced viewport height (320dp) at 200% font scale.
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(320.dp)) {
                        val blockMaxHeight = (maxHeight - 96.dp).coerceAtLeast(120.dp)
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState()),
                        ) {
                            Box(modifier = Modifier.fillMaxWidth().heightIn(max = blockMaxHeight)) {
                                BlockScreen(
                                    state = blockState,
                                    onSelectReason = {},
                                    onAsk = {},
                                    onClose = {},
                                )
                            }
                            BreakGlassFooter(entry = entry) {}
                        }
                    }
                }
            }
        }

        val openLabel = context.getString(R.string.break_glass_open)
        val applyLabel = context.getString(R.string.break_glass_apply)
        compose.onNodeWithText(openLabel).performScrollTo().performClick()
        compose.onNodeWithText(applyLabel).performScrollTo().assertExists()
    }

    @Test
    fun `QrScanSheet and all four modal dialogs scroll vertically and preserve security guards`() {
        val qrSheet = codeOnly(mainSource("java/com/jeffers/phonediary/media/QrScanSheet.kt"))
        assertTrue("QrScanSheet overlay must cap height", qrSheet.contains(".heightIn(max = maxOverlayHeight)"))
        assertTrue("QrScanSheet overlay must scroll vertically", qrSheet.contains(".verticalScroll(rememberScrollState())"))
        assertTrue("QrScanSheet must keep SecureDialogWindow()", qrSheet.contains("SecureDialogWindow()"))
        assertTrue("QrScanSheet must keep secureDialogProperties()", qrSheet.contains("secureDialogProperties("))

        val errorDialog = codeOnly(mainSource("java/com/jeffers/phonediary/screens/PdErrorDialog.kt"))
        assertTrue("PdErrorDialog must scroll vertically", errorDialog.contains("verticalScroll(rememberScrollState())"))
        assertTrue("PdErrorDialog must keep SecureDialogWindow()", errorDialog.contains("SecureDialogWindow()"))
        assertTrue("PdErrorDialog must keep secureDialogProperties()", errorDialog.contains("secureDialogProperties()"))

        val exportDialog =
            functionBody(
                codeOnly(mainSource("java/com/jeffers/phonediary/screens/TransferBackupFlow.kt")),
                "private fun ExportClearDialog(",
            )
        assertTrue("ExportClearDialog must scroll vertically", exportDialog.contains("verticalScroll(rememberScrollState())"))
        assertTrue("ExportClearDialog must keep SecureDialogWindow()", exportDialog.contains("SecureDialogWindow()"))
        assertTrue("ExportClearDialog must keep secureDialogProperties()", exportDialog.contains("secureDialogProperties()"))

        val diaryCopy = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryCopyCard.kt"))
        val scrollCount = Regex("""verticalScroll\(rememberScrollState\(\)\)""").findAll(diaryCopy).count()
        assertTrue("Both preview dialogs in DiaryCopyCard must scroll vertically", scrollCount >= 2)
        val secureWindowCount = Regex("""SecureDialogWindow\(\)""").findAll(diaryCopy).count()
        assertTrue("Both preview dialogs in DiaryCopyCard must keep SecureDialogWindow()", secureWindowCount >= 2)

        var dismissed = 0
        val longMessage = "This code has expired. ".repeat(12)
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    PdErrorDialog(sentence = longMessage, onDismiss = { dismissed++ })
                }
            }
        }
        compose.onNodeWithText("OK").performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun `GuardOverlayManager wraps its container in a fill-viewport ScrollView with security flags`() {
        val overlay = codeOnly(mainSource("java/com/jeffers/phonediary/guard/GuardOverlayManager.kt"))
        assertTrue("GuardOverlayManager must wrap container in ScrollView", overlay.contains("ScrollView(context)"))
        assertTrue("GuardOverlayManager ScrollView must set isFillViewport = true", overlay.contains("isFillViewport = true"))
        assertTrue("GuardOverlayManager must keep FLAG_SECURE", overlay.contains("FLAG_SECURE"))
        assertTrue(
            "GuardOverlayManager must keep filterTouchesWhenObscured = true",
            overlay.contains("filterTouchesWhenObscured = true"),
        )
        assertTrue("GuardOverlayManager must pin default dialer", overlay.contains("defaultDialerPackage"))
        assertTrue("GuardOverlayManager must pin default SMS app", overlay.contains("getDefaultSmsPackage"))
        assertTrue("GuardOverlayManager must attach ScrollView to WindowManager", overlay.contains("wm.addView(scrollView, params)"))
    }

    @Test
    fun `AuditRows removes nested verticalScroll and paginates large queues with Show more`() {
        val auditRowsBody =
            functionBody(
                codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryAuditParts.kt")),
                "internal fun AuditRows(",
            )
        assertFalse("AuditRows must not nest verticalScroll inside PairedTabPage", auditRowsBody.contains("verticalScroll("))
        assertFalse("AuditRows must not cap height at 480.dp", auditRowsBody.contains("480.dp"))

        val totalRows = AUDIT_PAGE_SIZE + 10
        val rows = (1..totalRows).map { index -> sampleAuditRow(index) }
        val expanded = mutableStateOf(emptySet<String>())

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    PairedTabPage {
                        AuditRows(
                            rows = rows,
                            expanded = expanded.value,
                            onToggle = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("Audit row 1").assertExists()
        compose.onAllNodesWithText("Audit row $totalRows").assertCountEquals(0)
        compose.onNodeWithText("Show more (10 remaining)").performScrollTo().performClick()
        compose.onNodeWithText("Audit row $totalRows").performScrollTo().assertExists()
        compose.onAllNodesWithText("Show more (10 remaining)").assertCountEquals(0)
    }

    @Test
    fun `PdEmptyState stacks vertically at 200 percent font scale and on narrow widths`() {
        val fontScale = mutableStateOf(1f)
        val widthDp = mutableStateOf(360.dp)

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = fontScale.value)) {
                PhoneDiaryTheme {
                    Box(modifier = Modifier.width(widthDp.value)) {
                        PdEmptyState(
                            illustration = R.drawable.ill_pd_quiet_day,
                            title = "No app limits right now.",
                            body = "Everything on this phone is open until a parent adds a limit.",
                        )
                    }
                }
            }
        }

        val horizontalBounds = compose.onNodeWithText("No app limits right now.").getUnclippedBoundsInRoot()
        assertTrue(
            "At 100% scale on 360dp, title sits beside the 96dp illustration (left=${horizontalBounds.left})",
            horizontalBounds.left >= 96.dp,
        )

        fontScale.value = 2f
        compose.waitForIdle()
        val scaledBounds = compose.onNodeWithText("No app limits right now.").getUnclippedBoundsInRoot()
        assertTrue(
            "At 200% scale, PdEmptyState stacks into a centered Column so title starts near left edge (left=${scaledBounds.left})",
            scaledBounds.left < 96.dp,
        )

        fontScale.value = 1f
        widthDp.value = 220.dp
        compose.waitForIdle()
        val narrowBounds = compose.onNodeWithText("No app limits right now.").getUnclippedBoundsInRoot()
        assertTrue(
            "On narrow widths (< 260dp), PdEmptyState stacks vertically (left=${narrowBounds.left})",
            narrowBounds.left < 96.dp,
        )
    }

    private fun sampleAuditRow(index: Int): DiaryAudit.RowReport =
        DiaryAudit.RowReport(
            table = "events",
            rowId = "#$index",
            kind = "app_usage",
            at = 1_700_000_000_000L + index,
            sizeBytes = 64,
            integrity = DiaryAudit.Integrity.INTACT,
            signature = DiaryAudit.Signature.VERIFIED,
            keyId = "key-1",
            storedHash = "aa",
            computedHash = "aa",
            hashCovers = "payload",
            link = null,
            previousLink = null,
            expectedLink = null,
            sentence = "Audit row $index",
            problems = emptyList(),
            columns = emptyList(),
            payload = emptyList(),
        )
}
