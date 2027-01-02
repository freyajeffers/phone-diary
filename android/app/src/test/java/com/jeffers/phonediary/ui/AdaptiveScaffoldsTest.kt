package com.jeffers.phonediary.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.DiaryAudit
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screens.AUDIT_ROW_PAGE_SIZE
import com.jeffers.phonediary.screens.AuditRows
import com.jeffers.phonediary.screens.PairedTabPage
import com.jeffers.phonediary.screens.SecureDialogWindow
import com.jeffers.phonediary.screens.secureDialogProperties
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
import java.io.File

/**
 * Verifies the shared scrollable dialog and adaptive screen scaffolds at 200% font scale on a
 * 360dp phone viewport, along with the layout and hardening contracts across all ten remediated
 * Android surfaces (WCAG 2.2 SC 1.4.4 Resize Text).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdaptiveScaffoldsTest {
    @get:Rule
    val compose = createComposeRule()

    @Before
    fun grantOverlayPermission() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(application).grantPermissions(android.Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `PdScrollableDialog at 200 percent font scale scrolls long body and keeps actions reachable`() {
        var hardened = 0
        var confirmed = 0
        var dismissed = 0
        val tailSentence = "Final line that must stay reachable by scrolling at 200% font scale."

        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    PdScrollableDialog(
                        onDismissRequest = { dismissed++ },
                        properties = secureDialogProperties(),
                        windowHardening = {
                            hardened++
                            SecureDialogWindow()
                        },
                        title = { Text("Confirm destructive action") },
                        confirmButton = { TextAction(label = "Confirm") { confirmed++ } },
                        dismissButton = { TextAction(label = "Cancel") { dismissed++ } },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm)) {
                                repeat(10) { index ->
                                    Text(
                                        "Paragraph ${index + 1}: This warning explains what will be " +
                                            "removed and how a parent can recover the phone later.",
                                    )
                                }
                                Text(tailSentence)
                            }
                        },
                    )
                }
            }
        }
        compose.waitForIdle()

        assertTrue("windowHardening must run inside the dialog window", hardened >= 1)
        compose.onNodeWithText("Confirm").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()

        compose.onNodeWithText(tailSentence).performScrollTo().assertIsDisplayed()
        maybeSaveScreenshot("/tmp/pd_scrollable_dialog_200.png")

        compose.onNodeWithText("Confirm").performClick()
        assertEquals(1, confirmed)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `PdAdaptiveScreen at 200 percent font scale bounds tall banner and footer while keeping content visible`() {
        var bannerClicked = 0
        var footerClicked = 0

        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    AppSurface {
                        PdAdaptiveScreen(
                            topBanner = {
                                PdCard(title = "Update available", modifier = Modifier.padding(PhoneDiarySpacing.Md)) {
                                    repeat(5) { idx ->
                                        Text("Digest line ${idx + 1}: ${"ab".repeat(16)}")
                                    }
                                    PdPrimaryButton(label = "Update now") { bannerClicked++ }
                                }
                            },
                            bottomFooter = {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(PhoneDiarySpacing.Md),
                                    verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
                                ) {
                                    repeat(4) { idx ->
                                        Text("Footer guidance line ${idx + 1} for break-glass code entry.")
                                    }
                                    PdPrimaryButton(label = "Apply code") { footerClicked++ }
                                }
                            },
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize().testTag("main-content").padding(PhoneDiarySpacing.Md),
                            ) {
                                Text("Primary screen content stays visible")
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        val mainBounds = compose.onNodeWithTag("main-content").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "main content must retain usable viewport height (${mainBounds.height}px)",
            mainBounds.height >= 100f,
        )
        compose.onNodeWithText("Primary screen content stays visible").assertIsDisplayed()

        compose
            .onNodeWithText("Update now")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, bannerClicked)

        compose
            .onNodeWithText("Apply code")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, footerClicked)

        maybeSaveScreenshot("/tmp/pd_adaptive_screen_200.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `PdEmptyState stacks vertically at 150 and 200 percent font scale`() {
        assertFalse(shouldStackEmptyState(1.0f))
        assertFalse(shouldStackEmptyState(1.49f))
        assertTrue(shouldStackEmptyState(1.5f))
        assertTrue(shouldStackEmptyState(2.0f))

        val title = "No limits set for this phone yet."
        val body = "When your parent sets a daily limit, it will appear here."

        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    AppSurface {
                        PdEmptyState(
                            illustration = R.drawable.ill_pd_quiet_day,
                            title = title,
                            body = body,
                            modifier = Modifier.testTag("empty-state").padding(PhoneDiarySpacing.Md),
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val container = compose.onNodeWithTag("empty-state").fetchSemanticsNode().boundsInRoot
        val titleBounds = compose.onNodeWithText(title).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "at 200% font scale, title should align with container start rather than sitting beside 96dp artwork " +
                "(title.left=${titleBounds.left}, container.left=${container.left})",
            titleBounds.left - container.left < 32f,
        )
        assertTrue("title must not clip past right edge", titleBounds.right <= container.right + 1f)

        maybeSaveScreenshot("/tmp/pd_empty_state_200.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `AuditRows pages incrementally inside PairedTabPage without nested verticalScroll`() {
        val totalRows = AUDIT_ROW_PAGE_SIZE + 5
        val rows =
            (1..totalRows).map { idx ->
                DiaryAudit.RowReport(
                    table = "events",
                    rowId = idx.toString(),
                    kind = "screen_on",
                    at = 1_700_000_000_000L + idx * 1_000L,
                    sizeBytes = 128,
                    integrity = DiaryAudit.Integrity.INTACT,
                    signature = DiaryAudit.Signature.VERIFIED,
                    keyId = "k1",
                    storedHash = "aa".repeat(16),
                    computedHash = "aa".repeat(16),
                    hashCovers = "row",
                    link = "bb".repeat(16),
                    previousLink = null,
                    expectedLink = "bb".repeat(16),
                    sentence = "Audit entry #$idx",
                    problems = emptyList(),
                    columns = listOf("id" to idx.toString()),
                    payload = emptyList(),
                )
            }

        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    AppSurface {
                        PairedTabPage {
                            AuditRows(rows = rows, expanded = emptySet(), onToggle = {})
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Audit entry #1").assertExists()
        assertEquals(
            "rows beyond first page must not be eagerly rendered",
            0,
            compose.onAllNodesWithText("Audit entry #${AUDIT_ROW_PAGE_SIZE + 1}").fetchSemanticsNodes().size,
        )

        compose
            .onNodeWithText("Show 5 more (5 remaining)")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Audit entry #${AUDIT_ROW_PAGE_SIZE + 1}").performScrollTo().assertIsDisplayed()

        val auditParts = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryAuditParts.kt"))
        val auditRowsBody = functionBody(auditParts, "internal fun AuditRows(")
        assertFalse("AuditRows must not nest a verticalScroll inside PairedTabPage", auditRowsBody.contains("verticalScroll("))
    }

    @Test
    fun `pdAdaptiveChromeHeight bounds single and dual chrome safely`() {
        assertEquals(0f, pdAdaptiveChromeHeight(0.dp).value, 0.01f)
        assertEquals(288f, pdAdaptiveChromeHeight(640.dp, maxFraction = 0.45f, hasBothChrome = false).value, 0.01f)
        assertEquals(144f, pdAdaptiveChromeHeight(640.dp, maxFraction = 0.45f, hasBothChrome = true).value, 0.01f)
        assertEquals(128f, pdAdaptiveChromeHeight(640.dp, maxFraction = 0.05f, hasBothChrome = false).value, 0.01f)
        assertEquals(384f, pdAdaptiveChromeHeight(640.dp, maxFraction = 0.95f, hasBothChrome = false).value, 0.01f)
    }

    @Test
    fun `every Compose AlertDialog in app migrates to PdScrollableDialog with hardening`() {
        val appFiles =
            allMainSources().filter { file ->
                file.canonicalPath.contains("/app/src/main/java/")
            }
        assertTrue("expected :app main sources", appFiles.isNotEmpty())

        val rawAlertDialogs =
            appFiles.filter { file ->
                Regex("""\bAlertDialog\s*\(""").containsMatchIn(codeOnly(file.readText()))
            }
        assertEquals(
            "every Compose AlertDialog in :app must migrate to PdScrollableDialog; remaining: $rawAlertDialogs",
            emptyList<File>(),
            rawAlertDialogs,
        )

        val migrated =
            appFiles.filter { file ->
                codeOnly(file.readText()).contains("PdScrollableDialog(")
            }
        assertTrue("expected migrated dialog call sites in :app", migrated.size >= 4)
        migrated.forEach { file ->
            val code = codeOnly(file.readText())
            assertTrue("${file.name} must pass secureDialogProperties()", code.contains("secureDialogProperties("))
            assertTrue("${file.name} must pass SecureDialogWindow()", code.contains("SecureDialogWindow()"))
        }
    }

    @Test
    fun `GuardOverlayManager wraps LinearLayout in ScrollView with fillViewport and preserves hardening`() {
        val overlay = codeOnly(mainSource("java/com/jeffers/phonediary/guard/GuardOverlayManager.kt"))
        assertTrue("GuardOverlayManager must wrap content in ScrollView", overlay.contains("ScrollView(context)"))
        assertTrue("ScrollView must set isFillViewport = true", overlay.contains("isFillViewport = true"))
        assertTrue("ScrollView must preserve touch filtering", overlay.contains("filterTouchesWhenObscured = true"))
        assertTrue("Overlay params must preserve FLAG_SECURE", overlay.contains("WindowManager.LayoutParams.FLAG_SECURE"))
    }

    @Test
    fun `BlockActivity declares adjustResize and uses PdAdaptiveScreen`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val start = manifest.indexOf("android:name=\".guard.BlockActivity\"")
        assertTrue("BlockActivity must be declared in AndroidManifest.xml", start >= 0)
        val tag = manifest.substring(start, manifest.indexOf('>', start))
        assertTrue(
            "BlockActivity must declare android:windowSoftInputMode=\"adjustResize\"",
            tag.contains("android:windowSoftInputMode=\"adjustResize\""),
        )

        val blockActivity = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))
        assertTrue("BlockActivity must use PdAdaptiveScreen", blockActivity.contains("PdAdaptiveScreen("))
    }

    private fun maybeSaveScreenshot(path: String) {
        if (System.getenv("PD_CAPTURE_SCAFFOLDS") != "1") return
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(path).outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }
}
