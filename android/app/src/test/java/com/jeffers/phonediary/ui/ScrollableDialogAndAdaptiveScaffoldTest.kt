package com.jeffers.phonediary.ui

import android.app.Application
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.DiaryAudit
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.guard.GuardOverlayManager
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screens.AUDIT_PAGE_SIZE
import com.jeffers.phonediary.screens.AuditRows
import com.jeffers.phonediary.screens.PairedTabPage
import com.jeffers.phonediary.screens.nextAuditVisibleCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSettings

/**
 * Verifies WCAG 2.2 SC 1.4.4 (200% font scale on a 360dp viewport) behavior across the shared
 * `core-ui` primitives ([PdScrollableDialog], [PdAdaptiveScreen], [PdScrollableSurface],
 * [PdEmptyState]) and the migrated surfaces (`AuditRows`, `GuardOverlayManager`, `BlockActivity`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScrollableDialogAndAdaptiveScaffoldTest {
    @get:Rule
    val compose = createComposeRule()

    // -----------------------------------------------------------------------
    // 1. Pure layout arithmetic & contracts
    // -----------------------------------------------------------------------

    @Test
    fun `adaptive slot max height scales and clamps cleanly`() {
        assertEquals(256.dp, pdAdaptiveSlotMaxHeight(640.dp, 0.4f))
        assertEquals(0.dp, pdAdaptiveSlotMaxHeight(0.dp, 0.4f))
        assertEquals(0.dp, pdAdaptiveSlotMaxHeight((-10).dp, 0.4f))
        assertEquals(640.dp, pdAdaptiveSlotMaxHeight(640.dp, 1.5f))
        assertEquals(0.dp, pdAdaptiveSlotMaxHeight(640.dp, -0.2f))
    }

    @Test
    fun `empty state stacks at 1_5x font scale and above`() {
        assertFalse(shouldStackEmptyState(1.0f))
        assertFalse(shouldStackEmptyState(1.49f))
        assertTrue(shouldStackEmptyState(1.5f))
        assertTrue(shouldStackEmptyState(2.0f))
    }

    @Test
    fun `audit row paging advances incrementally and clamps at total`() {
        assertEquals(25, AUDIT_PAGE_SIZE)
        assertEquals(50, nextAuditVisibleCount(current = 25, total = 60))
        assertEquals(60, nextAuditVisibleCount(current = 50, total = 60))
        assertEquals(12, nextAuditVisibleCount(current = 10, total = 12))
    }

    @Test
    fun `BlockActivity declares adjustResize and AuditRows removes nested scroll`() {
        val manifest = mainSource("AndroidManifest.xml")
        val blockEntry =
            Regex("""<activity[^>]*android:name="\.guard\.BlockActivity"[^>]*/>""")
                .find(manifest)
                ?.value
        assertNotNull("BlockActivity must be declared in AndroidManifest.xml", blockEntry)
        assertTrue(
            "BlockActivity must declare android:windowSoftInputMode=\"adjustResize\"",
            blockEntry!!.contains("""android:windowSoftInputMode="adjustResize""""),
        )

        val auditSource = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryAuditParts.kt"))
        val auditRows = functionBody(auditSource, "internal fun AuditRows(")
        assertFalse("AuditRows must not nest a verticalScroll inside PairedTabPage", auditRows.contains("verticalScroll("))
    }

    // -----------------------------------------------------------------------
    // 2. PdScrollableDialog at 200% font scale
    // -----------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `PdScrollableDialog scrolls long content and keeps action buttons clickable at 200 percent font scale`() {
        var hardened = false
        var confirmed = 0
        var dismissed = 0

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    PdScrollableDialog(
                        onDismissRequest = { dismissed++ },
                        windowHardening = { hardened = true },
                        title = { Text("Export and clear this phone?") },
                        confirmButton = {
                            PdDangerButton(label = "Export and clear") { confirmed++ }
                        },
                        dismissButton = {
                            TextAction(label = "Cancel") { dismissed++ }
                        },
                    ) {
                        repeat(12) { index ->
                            Text(
                                text = "Line $index: The backup will be written and registered before anything is cleared.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }

        assertTrue("windowHardening slot must run inside the dialog", hardened)
        compose.onNodeWithText("Export and clear").assertIsDisplayed().performClick()
        assertEquals(1, confirmed)
        compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        assertEquals(1, dismissed)
        compose
            .onNodeWithText("Line 11: The backup will be written and registered before anything is cleared.")
            .performScrollTo()
            .assertIsDisplayed()
    }

    // -----------------------------------------------------------------------
    // 3. PdAdaptiveScreen & PdScrollableSurface at 200% font scale
    // -----------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `PdAdaptiveScreen bounds tall banner and footer while keeping all actions reachable at 200 percent font scale`() {
        var bannerClicked = 0
        var mainClicked = 0
        var footerClicked = 0

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    AppSurface {
                        PdAdaptiveScreen(
                            topBanner = {
                                Column(
                                    modifier = Modifier.padding(PhoneDiarySpacing.Md),
                                    verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
                                ) {
                                    repeat(6) { idx ->
                                        Text("SHA-256 digest line $idx: 0123456789abcdef0123456789abcdef")
                                    }
                                    PdPrimaryButton(label = "Update now") { bannerClicked++ }
                                }
                            },
                            bottomFooter = {
                                Column(
                                    modifier = Modifier.padding(PhoneDiarySpacing.Md),
                                    verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
                                ) {
                                    repeat(4) { idx ->
                                        Text("Parent unlock helper sentence $idx")
                                    }
                                    PdPrimaryButton(label = "Apply code") { footerClicked++ }
                                }
                            },
                        ) {
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxSize()
                                        .verticalScroll(rememberScrollState())
                                        .padding(PhoneDiarySpacing.Md),
                            ) {
                                Text("Main screen content")
                                PdSecondaryButton(label = "Main action") { mainClicked++ }
                            }
                        }
                    }
                }
            }
        }

        compose
            .onNodeWithText("Update now")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, bannerClicked)

        compose
            .onNodeWithText("Main action")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, mainClicked)

        compose
            .onNodeWithText("Apply code")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, footerClicked)
    }

    @Test
    @Config(qualifiers = "w360dp-h320dp-mdpi")
    fun `PdAdaptiveScreen keeps footer action reachable in short IME-open viewport at 200 percent font scale`() {
        var applied = 0

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    AppSurface {
                        PdAdaptiveScreen(
                            bottomFooter = {
                                Column(
                                    modifier = Modifier.padding(PhoneDiarySpacing.Md),
                                    verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
                                ) {
                                    Text("Enter the six-digit parent code to unlock this app temporarily.")
                                    PdPrimaryButton(label = "Apply code") { applied++ }
                                }
                            },
                        ) {
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxSize()
                                        .verticalScroll(rememberScrollState())
                                        .padding(PhoneDiarySpacing.Md),
                            ) {
                                Text("This app is paused for today.")
                                PdSecondaryButton(label = "Close") {}
                            }
                        }
                    }
                }
            }
        }

        compose
            .onNodeWithText("Apply code")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, applied)
        compose.onNodeWithText("Close").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h360dp-mdpi")
    fun `PdScrollableSurface scrolls tall overlay copy to reach dismiss action at 200 percent font scale`() {
        var dismissed = 0

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    PdScrollableSurface(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        repeat(8) { idx ->
                            Text("Point the camera at the code on the parent's screen ($idx).")
                        }
                        TextAction(label = "Type the code instead") { dismissed++ }
                    }
                }
            }
        }

        compose
            .onNodeWithText("Type the code instead")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, dismissed)
    }

    // -----------------------------------------------------------------------
    // 4. PdEmptyState responsive stacking
    // -----------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `PdEmptyState stacks vertically at 200 percent font scale so text gets full width`() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        PdEmptyState(
                            illustration = R.drawable.ill_pd_quiet_day,
                            title = "Nothing recorded yet.",
                            body = "When this phone records an event, it appears here.",
                            modifier = Modifier.testTag("empty_state"),
                        )
                    }
                }
            }
        }

        val containerBounds = compose.onNodeWithTag("empty_state").getUnclippedBoundsInRoot()
        val titleBounds = compose.onNodeWithText("Nothing recorded yet.").getUnclippedBoundsInRoot()
        // Stacked vertically: title starts at the container's left edge instead of offset by 96dp + gap.
        assertTrue(
            "Title should start at container start when stacked (title.left=${titleBounds.left}, container.left=${containerBounds.left})",
            (titleBounds.left - containerBounds.left) < 16.dp,
        )
    }

    // -----------------------------------------------------------------------
    // 5. AuditRows incremental paging inside PairedTabPage
    // -----------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `AuditRows pages incrementally inside PairedTabPage without a nested scroll trap`() {
        val rows =
            (1..30).map { index ->
                DiaryAudit.RowReport(
                    table = "events",
                    rowId = "#$index",
                    kind = "app_usage",
                    at = 0L,
                    sizeBytes = 64,
                    integrity = DiaryAudit.Integrity.INTACT,
                    signature = DiaryAudit.Signature.NOT_SIGNED,
                    keyId = "",
                    storedHash = null,
                    computedHash = "hash-$index",
                    hashCovers = "payload",
                    link = null,
                    previousLink = null,
                    expectedLink = null,
                    sentence = "Audit event sentence #$index",
                    problems = emptyList(),
                    columns = emptyList(),
                    payload = emptyList(),
                )
            }

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme {
                    PairedTabPage {
                        AuditRows(
                            rows = rows,
                            expanded = emptySet(),
                            onToggle = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("Audit event sentence #1").assertIsDisplayed()
        compose.onNodeWithText("Audit event sentence #26").assertDoesNotExist()

        compose
            .onNodeWithText("Show more rows (5 remaining)")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        compose
            .onNodeWithText("Audit event sentence #30")
            .performScrollTo()
            .assertIsDisplayed()
    }

    // -----------------------------------------------------------------------
    // 6. GuardOverlayManager ScrollView + security flags
    // -----------------------------------------------------------------------

    @Test
    fun `GuardOverlayManager wraps its LinearLayout in a hardened ScrollView with isFillViewport`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ShadowSettings.setCanDrawOverlays(true)
        GuardOverlayManager.dismiss(context)

        try {
            val shown = GuardOverlayManager.show(context, "Paused", "Time is up for today.")
            assertTrue("GuardOverlayManager.show should succeed when overlay permission is granted", shown)

            val field = GuardOverlayManager::class.java.getDeclaredField("activeView")
            field.isAccessible = true
            val root = field.get(GuardOverlayManager) as? ScrollView
            assertNotNull("activeView must be a ScrollView root", root)
            assertTrue("ScrollView must set isFillViewport = true", root!!.isFillViewport)
            assertTrue("ScrollView root must set filterTouchesWhenObscured = true", root.filterTouchesWhenObscured)
            assertTrue("ScrollView must wrap the LinearLayout content", root.getChildAt(0) is LinearLayout)

            val params = root.layoutParams as? WindowManager.LayoutParams
            assertNotNull("WindowManager params must be attached to the ScrollView root", params)
            assertTrue(
                "Overlay window must preserve FLAG_SECURE",
                (params!!.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
            )
        } finally {
            GuardOverlayManager.dismiss(context)
        }
    }
}
