package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.data.DiaryAudit
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.UpdateStatusState
import com.jeffers.phonediary.db.ChainLink
import com.jeffers.phonediary.db.EventRow
import com.jeffers.phonediary.guard.BlockCause
import com.jeffers.phonediary.guard.BlockScreen
import com.jeffers.phonediary.guard.BlockScreenState
import com.jeffers.phonediary.screens.AuditFilters
import com.jeffers.phonediary.screens.AuditRow
import com.jeffers.phonediary.screens.AuditSummary
import com.jeffers.phonediary.screens.OwnerStatusDetails
import com.jeffers.phonediary.screens.PairedTab
import com.jeffers.phonediary.screens.PairedTabStrip
import com.jeffers.phonediary.security.Sha256
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * The visual matrix: five themes x three widths x two font scales, rendered for real.
 *
 * This is the repository's only test that paints Compose. Everything else about the UI is a
 * source-level contract because that was the only way to check a composable here; Robolectric
 * 4.18 ships a native graphics runtime for linux-aarch64 as well as x86_64, so the matrix
 * runs on the developer host and in CI, and the golden PNGs it writes are reviewed like any
 * other change to the file that produced them.
 *
 * What the images are for: the exit gate's claim is that a screen survives the five modes
 * (light, dark, OLED, high-contrast light, high-contrast dark), the compact/medium/expanded
 * widths this app targets (320dp, 600dp, 1024dp) and a reader at 200% font scale. A golden is
 * the only artefact that
 * can hold that claim for colour, because a colour is not in the source once it is in a
 * theme — it is in the pixels.
 *
 * What the assertions are for: a golden that is wrong and re-recorded is a silent
 * regression, so every capture also measures the tree. The rule is horizontal: no node may
 * extend past the window's right edge. That is the failure 200% type actually causes — a
 * chip row or a badge that refuses to wrap — and it fails here even when somebody has just
 * "accepted" the new picture.
 *
 * Motion is frozen on purpose. A breathing skeleton or a drawing tick caught mid-frame would
 * make every run a different image; the matrix provides `LocalReducedMotion` (and a zero
 * scale) so what is captured is the end state a reader who asked for stillness gets. The
 * moving states are covered by `CalmSkeletonTest` and `MotionTokensTest`, which read the
 * arithmetic rather than the frame.
 *
 * Goldens live beside the sources (`src/test/screenshots/matrix`). Record with
 * `./gradlew :app:recordRoborazziDebug`, compare with `:app:verifyRoborazziDebug`, and treat
 * a changed PNG as a review item, not as a test to update until it passes.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneDiaryVisualMatrixTest {
    @get:Rule
    val compose = createComposeRule()

    private val theme = mutableStateOf(PhoneDiaryThemeMode.Light)
    private val fontScale = mutableStateOf(1f)
    private val surface = mutableStateOf(MatrixSurface.DiaryList)

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun `compact viewport, five themes, both font scales`() = renderMatrix(MatrixViewport.COMPACT)

    @Test
    @Config(qualifiers = "w600dp-h960dp-mdpi")
    fun `medium viewport, five themes, both font scales`() = renderMatrix(MatrixViewport.MEDIUM)

    @Test
    @Config(qualifiers = "w1024dp-h800dp-mdpi")
    fun `expanded viewport, five themes, both font scales`() = renderMatrix(MatrixViewport.EXPANDED)

    /**
     * Draws each surface once and captures it at every size, mode and scale.
     *
     * One composition, driven by state: the theme and the font scale are hoisted so a capture
     * is a recomposition rather than a second `setContent`, which a compose test rule allows
     * only once per test. The reduced-motion locals are provided here rather than read from
     * the platform because a Robolectric device's animator scale is whatever the test runner
     * left it at, and a golden that depends on it would differ between hosts.
     */
    private fun renderMatrix(viewport: MatrixViewport) {
        check(MatrixViewport.entries.size == 3) { "The visual matrix must have compact, medium and expanded viewports" }
        check(PhoneDiaryThemeMode.entries.size == 5) { "The visual matrix must use every source-defined theme" }
        check(FONT_SCALES == listOf(1f, 2f)) { "The visual matrix must include 100% and 200% type" }
        check(MatrixSurface.entries.size >= 4) { "The visual matrix needs the four key screen states" }
        check(pdWindowSizeClass(viewport.widthDp.dp) == viewport.windowSizeClass)
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(base.density, fontScale.value),
            ) {
                PhoneDiaryTheme(theme.value) {
                    AppSurface {
                        // Inside AppSurface, not outside it: the surface resolves the
                        // platform's own scale, so a test that provided these values higher
                        // up would be overridden by the provider this composable installs.
                        CompositionLocalProvider(
                            LocalReducedMotion provides true,
                            LocalMotionScale provides 0f,
                        ) {
                            when (surface.value) {
                                MatrixSurface.DiaryList -> DiaryListPlate()
                                MatrixSurface.EntryDetail -> EntryDetailPlate()
                                MatrixSurface.Editor -> EditorPlate()
                                MatrixSurface.SettingsEmpty -> SettingsEmptyPlate()
                                MatrixSurface.Kit -> KitPlate()
                                MatrixSurface.Guard -> GuardPlate()
                                MatrixSurface.Status -> StatusPlate()
                                MatrixSurface.Paired -> PairedPlate()
                                MatrixSurface.Audit -> AuditPlate()
                            }
                        }
                    }
                }
            }
        }

        for (which in MatrixSurface.entries) {
            for (mode in PhoneDiaryThemeMode.entries) {
                for (scale in FONT_SCALES) {
                    surface.value = which
                    theme.value = mode
                    fontScale.value = scale
                    compose.waitForIdle()
                    assertNoHorizontalOverflow("${viewport.slug}/${mode.id}/font$scale/${which.slug}")
                    compose
                        .onRoot()
                        .captureRoboImage(
                            "src/test/screenshots/matrix/${viewport.slug}-${mode.id}-font${scale.toInt()}-${which.slug}.png",
                        )
                }
            }
        }
    }

    /**
     * Fails when any node's right edge is past the window's.
     *
     * Scrollable content is allowed to be taller than the window — that is what a scroll is —
     * so only the horizontal axis is asserted. A node clipped by the reading column still
     * reports its laid-out width, which is the point: a row that *wants* 400dp on a 320dp
     * phone is the defect, whether or not the phone chose to clip it.
     */
    private fun assertNoHorizontalOverflow(case: String) {
        val root = compose.onRoot().fetchSemanticsNode()
        val window = root.size.width.toFloat()
        var worst = 0f
        var culprit = ""

        fun walk(node: SemanticsNode) {
            node.children.forEach { child ->
                val bounds = child.boundsInRoot
                val overhang = bounds.right - window
                if (overhang > worst) {
                    worst = overhang
                    culprit = "$child.config at $bounds"
                }
                walk(child)
            }
        }
        walk(root)
        assertTrue(
            "at $case a node is ${worst.toInt()}px past the ${window.toInt()}px window: $culprit",
            worst <= 0.5f,
        )
    }

    /** The three representative widths derived from PdWindowSizeClass's breakpoints. */
    private enum class MatrixViewport(
        val slug: String,
        val widthDp: Int,
        val windowSizeClass: PdWindowSizeClass,
    ) {
        COMPACT("compact", 320, PdWindowSizeClass.COMPACT),
        MEDIUM("medium", 600, PdWindowSizeClass.MEDIUM),
        EXPANDED("expanded", 1024, PdWindowSizeClass.EXPANDED),
    }

    private enum class MatrixSurface(
        val slug: String,
    ) {
        DiaryList("diary-list"),
        EntryDetail("entry-detail"),
        Editor("editor"),
        SettingsEmpty("settings-empty"),
        Kit("kit"),
        Guard("guard"),
        Status("status"),

        /**
         * The paired home's strip, at every theme and both font scales.
         *
         * The tab strip is the one new control this split added, and it is the one that has
         * to survive 200% type: five labels in a row that clips loses a page instead of
         * wrapping it. Painted on the same paper the screen uses, with each tab's selected
         * state alternating so both states are in every image.
         */
        Paired("paired"),

        /**
         * The Diary audit's rows, at every theme and both font scales.
         *
         * The audit is the densest thing the child sees: a sentence, two badges and a table
         * name per row, then every column and every payload key when one is expanded. If
         * anything in this app overflows at 200% type it is this, so it is painted -- one
         * intact row, one broken row with its details open, and the summary above them.
         */
        Audit("audit"),
    }

    private companion object {
        /** 100% and the 200% the plan names. A layout that survives both is the gate. */
        val FONT_SCALES = listOf(1f, 2f)
    }
}

/** Fixed inputs keep every matrix image independent of the host clock and network. */
private object VisualMatrixFixtures {
    val clock: Clock = Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC)
    val nowMillis: Long
        get() = clock.millis()

    const val DATE_LABEL = "Monday, December 20, 2026"
    const val ENTRY_TITLE = "Browser activity"
    const val ENTRY_BODY = "Chrome was open for 12 minutes while the family plan was active."
}

/** The diary list with fixed entries, dates and sync state. */
@Composable
private fun DiaryListPlate() {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(PhoneDiarySpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
    ) {
        Text("Diary", style = MaterialTheme.typography.headlineMedium)
        PdCalloutBox(
            sentence = "3 entries recorded · last synced at 10:00 UTC",
            tone = PdBadgeTone.Ok,
        )
        PdCard(title = "Entries") {
            Text(VisualMatrixFixtures.DATE_LABEL, style = MaterialTheme.typography.labelLarge)
            PdStatusBadge(label = "Browser activity", tone = PdBadgeTone.Active)
            Text(VisualMatrixFixtures.ENTRY_BODY, style = MaterialTheme.typography.bodyMedium)
            Text("10:00 UTC · 12 minutes", style = MaterialTheme.typography.bodySmall)
        }
        PdCard {
            Text("Notification received", style = MaterialTheme.typography.titleMedium)
            Text("A family-approved notification was recorded.", style = MaterialTheme.typography.bodyMedium)
            Text("09:42 UTC", style = MaterialTheme.typography.bodySmall)
        }
        PdCard {
            Text("Screen snapshot", style = MaterialTheme.typography.titleMedium)
            Text("A snapshot is available for review.", style = MaterialTheme.typography.bodyMedium)
            Text("09:30 UTC", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** One diary entry expanded into its deterministic detail state. */
@Composable
private fun EntryDetailPlate() {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(PhoneDiarySpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
    ) {
        Text("Entry detail", style = MaterialTheme.typography.headlineMedium)
        PdCard(title = VisualMatrixFixtures.ENTRY_TITLE) {
            PdStatusBadge(label = "Recorded", tone = PdBadgeTone.Ok)
            Text(VisualMatrixFixtures.DATE_LABEL, style = MaterialTheme.typography.labelLarge)
            Text("10:00 UTC · 12 minutes", style = MaterialTheme.typography.bodySmall)
            Text(VisualMatrixFixtures.ENTRY_BODY, style = MaterialTheme.typography.bodyLarge)
            PdCalloutBox(
                sentence = "This entry is visible to the family account that manages this phone.",
                tone = PdBadgeTone.Neutral,
            )
        }
        PdCard(title = "Entry metadata") {
            Text("Package", style = MaterialTheme.typography.labelLarge)
            Text("com.android.chrome", style = MaterialTheme.typography.bodyMedium)
            Text("Source", style = MaterialTheme.typography.labelLarge)
            Text("On-device activity receipt", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** The editor with stable values and no live network or clock dependencies. */
@Composable
private fun EditorPlate() {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(PhoneDiarySpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
    ) {
        Text("Edit diary entry", style = MaterialTheme.typography.headlineMedium)
        PdCard(title = "Entry") {
            OutlinedTextField(
                value = VisualMatrixFixtures.ENTRY_TITLE,
                onValueChange = {},
                label = { Text("Title") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = VisualMatrixFixtures.ENTRY_BODY,
                onValueChange = {},
                label = { Text("Description") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            PdPrimaryButton(label = "Save entry", onClick = {})
            PdSecondaryButton(label = "Cancel", onClick = {})
        }
    }
}

/** Settings with an explicit empty state instead of time- or backend-dependent content. */
@Composable
private fun SettingsEmptyPlate() {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(PhoneDiarySpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)
        PdCard(title = "Saved preferences") {
            Text("No custom settings saved yet.", style = MaterialTheme.typography.titleMedium)
            Text(
                "The default family controls are active. Add a preference when you are ready.",
                style = MaterialTheme.typography.bodyMedium,
            )
            PdCalloutBox(
                sentence = "Nothing is being synchronized while this empty state is shown.",
                tone = PdBadgeTone.Neutral,
            )
            PdSecondaryButton(label = "Add a setting", onClick = {})
        }
    }
}

/**
 * The component kit as a page: every component the screens are built from, in the order a
 * reader meets them, so a mode or a font scale that breaks one is visible in one image.
 */
@Composable
private fun KitPlate() {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(PhoneDiarySpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
    ) {
        PdStatusBanner(
            tone = PdBadgeTone.Bad,
            title = "The guard is off",
            sentence = "Phone Diary cannot pause apps until accessibility is turned back on.",
            action = { PdSecondaryButton(label = "Open settings", onClick = {}) },
        )
        PdCard(title = "Today's limits") {
            PdLimitProgressRow(
                sentence = "Browser — 20 of 30 minutes left",
                fraction = 0.33f,
                announced = ProgressBarRangeInfo(0.33f, 0f..1f),
                note = "A parent added 10 minutes this morning.",
                urgency = LimitUrgency.LOW,
            )
            PdLimitProgressRow(
                sentence = "Chat — no time left",
                fraction = 1f,
                announced = ProgressBarRangeInfo(1f, 0f..1f),
                urgency = LimitUrgency.SPENT,
            )
        }
        PdConsentCard(
            title = "Location",
            body = "Where this phone has been, coarsened to about a street before it is uploaded.",
            status = "Enabled on this phone and recorded by the server",
            checked = true,
        )
        PdCalloutBox(
            sentence = "Saved. The portal will show the new name after the next check-in.",
            tone = PdBadgeTone.Ok,
            announce = true,
        )
        PdCard(title = "Reading your diary") {
            CalmSkeleton(lines = 3, label = "Reading your diary")
            Text("Placeholder above, content below.", style = MaterialTheme.typography.bodySmall)
        }
        PdStatusBadge(label = "managed", tone = PdBadgeTone.Ok)
        PdStatusBadge(label = "could not verify", tone = PdBadgeTone.Warn)
        PdPrimaryButton(label = "Save name", onClick = {})
        PdSecondaryButton(label = "Not now", onClick = {})
        PdDangerButton(label = "Start over", onClick = {})
    }
}

/**
 * The guard screen at the moment it matters: a spent daily limit with the ask available.
 *
 * The block screen is the surface a child sees when they are already unhappy, at the moment
 * they are most likely to be holding the phone awkwardly and squinting at it — which is why
 * it is in the matrix at 200% as well as at the default scale.
 */
@Composable
private fun GuardPlate() {
    BlockScreen(
        state =
            BlockScreenState(
                packageName = "com.android.chrome",
                appLabel = "Browser",
                cause = BlockCause.DAILY_LIMIT,
                budgetSeconds = 1800,
                usedSeconds = 1800,
                enrolled = true,
            ),
        onSelectReason = {},
        onAsk = {},
        onClose = {},
    )
}

/** The child-facing management facts, including the browser and update controls. */
@Composable
private fun StatusPlate() {
    PdCard(title = "Device management") {
        OwnerStatusDetails(
            DeviceOwnerStatus(
                isOwner = true,
                restrictions = listOf("no_factory_reset", "no_config_wifi"),
                uninstallBlocked = true,
                userControlDisabled = true,
                suspendedPackages = listOf("com.example.game"),
                hiddenPackages = emptyList(),
                lockTaskPackages = listOf("com.jeffers.phonediary"),
                privateDns = "locked to dns.example",
                vpn = "com.example.vpn (lockdown=true)",
                frpAccounts = 1,
                hardeningProfile = ManagedDevicePolicy.HardeningProfile.STRICT,
                affiliationIds = emptySet(),
                expectedAffiliationId = "family",
                updateStatus = UpdateStatusState(),
                browserBundle = "com.android.chrome, com.brave.browser",
                updatePolicy = "windowed 22:00–06:00",
                readState = DeviceOwnerStatusReadState.CONFIRMED_OWNER,
            ),
        )
    }
}

/**
 * The paired home's tab strip, as the page a reader chooses from.
 *
 * Two strips, each with a different page selected, so one image holds both states of the one
 * control that decides which page a reader sees. A `FlowRow` inside a fixed-width plate is
 * exactly the case 200% type breaks if it is a `Row`, and the matrix's horizontal-overflow
 * assertion is what turns that into a failure rather than a clipped picture.
 */
@Composable
private fun PairedPlate() {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(PhoneDiarySpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xl),
    ) {
        PairedTabStrip(selected = PairedTab.Home, onSelect = {})
        PairedTabStrip(selected = PairedTab.Diary, onSelect = {})
    }
}

/**
 * The Diary audit's densest state: the summary, an intact row, and a broken row with its
 * details open.
 *
 * Built from a real [DiaryAudit.Report] over rows this file made up rather than from
 * hand-written strings, so the plate paints what the page would paint -- including the
 * unknown-key marking and the chain lines -- and a change to how a row is drawn shows up in
 * the golden instead of being hidden behind a literal.
 */
@Composable
private fun AuditPlate() {
    val report =
        remember {
            val good =
                EventRow(
                    seq = 1,
                    eventId = "6b1c2d3e-0000-4000-8000-00000000aa01",
                    eventType = "NOTIFICATION_POSTED",
                    notificationKey = "com.example.chat|0|chat",
                    contentHash = "collector-digest",
                    payload = """{"package":"com.example.chat","text":"hello","observed_at":"2026-12-20T10:00:00Z"}""",
                ).let { row -> row.copy(payloadSha256 = Sha256.hex(row.payload)) }
            val broken =
                EventRow(
                    seq = 2,
                    eventId = "6b1c2d3e-0000-4000-8000-00000000aa02",
                    eventType = "SCREEN_TEXT",
                    notificationKey = null,
                    contentHash = null,
                    payload = """{"package_name":"com.example.browser","screen_text":"a page","future_field":42}""",
                ).let { row -> row.copy(payloadSha256 = "00".repeat(32)) }
            val linked = good.copy(chainHash = ChainLink.next(null, good))
            DiaryAudit.audit(DiaryAudit.Snapshot(events = listOf(linked, broken)), now = VisualMatrixFixtures.nowMillis)
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(PhoneDiarySpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
    ) {
        AuditSummary(report)
        AuditFilters(selected = DiaryAudit.Filter.EVERYTHING, counts = { report.filtered(it).size }, onSelect = {})
        report.rows.forEach { row ->
            AuditRow(row = row, expanded = row.integrity == DiaryAudit.Integrity.BROKEN, onToggle = {})
        }
    }
}
