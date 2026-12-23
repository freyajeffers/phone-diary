package com.jeffers.phonediary.guard

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.moduleMainDir
import com.jeffers.phonediary.moduleResFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R12-A1-02: the three ways a split screen escaped the guard.
 *
 *   1. a pane was only watched when `usage` was collected as well as having a rule, so a
 *      family that paused the phone without collecting usage got a second window with no
 *      pause, no bedtime and no limit;
 *   2. the service listened to `TYPE_WINDOW_STATE_CHANGED` only, and a pane added from the
 *      recent-apps button changes the *window list*, not the state of the app in front;
 *   3. the block screen suppressed enforcement for every package while it was up, so the
 *      other half of the split ran free while the first one was blocked.
 *
 * The bookkeeping is pure (`SidePanes` + `PaneScope`), which is what lets a JVM test drive
 * cases 1 and 3 without an accessibility service; case 2 is a configuration and event
 * filter, so it is pinned at the source where it is written.
 */
class SidePanesTest {
    // --- Which panes are watched at all (R12-A1-02, first half) ------------------------

    @Test
    fun `a managed package is watched whether or not usage is collected`() {
        // The P0 in one assertion: `usage` is not an argument, so it cannot switch
        // enforcement off. Its absence from the signature is the fix.
        assertTrue(
            PaneScope.watch(
                packageName = "com.example.video",
                managed = setOf("com.example.video"),
                exempt = emptySet(),
                pauseCoversUnmanaged = false,
            ),
        )
    }

    @Test
    fun `an unmanaged package is watched only when the pause covers every app`() {
        val unmanaged = "com.example.game"
        assertFalse(
            PaneScope.watch(
                packageName = unmanaged,
                managed = setOf("com.example.video"),
                exempt = emptySet(),
                pauseCoversUnmanaged = false,
            ),
        )
        assertTrue(
            PaneScope.watch(
                packageName = unmanaged,
                managed = setOf("com.example.video"),
                exempt = emptySet(),
                pauseCoversUnmanaged = true,
            ),
        )
    }

    @Test
    fun `exemptions win over a pause that covers every app`() {
        for (exempt in listOf("com.android.launcher3", "com.example.keyboard", SYSTEM_UI)) {
            assertFalse(
                "$exempt must never be blocked",
                PaneScope.watch(
                    packageName = exempt,
                    managed = setOf(exempt),
                    exempt = setOf(exempt),
                    pauseCoversUnmanaged = true,
                ),
            )
        }
    }

    @Test
    fun `a blank package is not a pane`() {
        assertFalse(PaneScope.watch("", managed = setOf(""), exempt = emptySet(), pauseCoversUnmanaged = true))
    }

    // --- The bookkeeping -----------------------------------------------------------------

    @Test
    fun `a pane is opened once, accrued, and enforced on the same pass`() {
        val harness = Harness(screen = listOf(VIDEO))
        harness.panes.reconcile(VIDEO_OWNER, harness.eligible, nowElapsedMillis = 0, emitEndedEvents = false)

        assertEquals(listOf(VIDEO), harness.opened)
        assertEquals(listOf(VIDEO), harness.enforced)
        assertEquals(emptyList<Pair<String, Boolean>>(), harness.closed)
    }

    @Test
    fun `a pane that disappears is closed in the pass that notices`() {
        val harness = Harness(screen = listOf(VIDEO))
        harness.panes.reconcile(VIDEO_OWNER, harness.eligible, 0, emitEndedEvents = false)
        // The child drags the second window away: the window list no longer holds it.
        harness.screen = emptyList()
        harness.panes.reconcile(VIDEO_OWNER, harness.eligible, 60_000, emitEndedEvents = true)

        assertEquals(listOf(VIDEO to true), harness.closed)
        assertEquals("a closed pane must not be re-checked", listOf(VIDEO), harness.enforced)
    }

    @Test
    fun `a content change does not write a row for a pane that is still there`() {
        val harness = Harness(screen = listOf(VIDEO))
        harness.panes.reconcile(VIDEO_OWNER, harness.eligible, 0, emitEndedEvents = false)
        harness.panes.reconcile(VIDEO_OWNER, harness.eligible, 30_000, emitEndedEvents = false)

        assertEquals(emptyList<Pair<String, Boolean>>(), harness.closed)
    }

    @Test
    fun `panes are enforced with no app in front, which is the block screen's case`() {
        // The block screen takes focus, so the reconciliation that follows it passes null;
        // the pane beside our own screen must still be checked and still be blocked.
        val harness = Harness(screen = listOf(VIDEO))
        harness.panes.reconcile(null, harness.eligible, 0, emitEndedEvents = true)

        assertEquals(listOf(VIDEO), harness.opened)
        assertEquals(listOf(VIDEO), harness.enforced)
    }

    @Test
    fun `closeAll closes what is on screen and nothing else`() {
        val harness = Harness(screen = listOf(VIDEO, GAME))
        harness.panes.reconcile(VIDEO_OWNER, harness.eligible, 0, emitEndedEvents = false)
        harness.panes.closeAll()
        harness.panes.closeAll()

        assertEquals(listOf(VIDEO to true, GAME to true), harness.closed)
    }

    @Test
    fun `the soonest pane deadline is the one the tick arms for`() {
        val harness = Harness(screen = listOf(VIDEO, GAME))
        harness.panes.reconcile(VIDEO_OWNER, harness.eligible, 0, emitEndedEvents = false)

        assertEquals(
            12_000L,
            harness.panes.soonestDeadline { pkg -> if (pkg == GAME) 12_000L else 40_000L }!!,
        )
        harness.screen = emptyList()
        harness.panes.closeAll()
        assertNull("no panes left, nothing to arm", harness.panes.soonestDeadline { 40_000L })
    }

    // --- The event filter and the block screen (source contracts) -------------------------

    @Test
    fun `the feature guard manifest exposes no side-pane component`() {
        val manifest = File(moduleMainDir("feature-guard"), "AndroidManifest.xml").readText()
        assertFalse(manifest.contains("<activity"))
        assertFalse(manifest.contains("<receiver"))
        assertFalse(manifest.contains("<service"))
        assertFalse(manifest.contains("<provider"))
        assertFalse(manifest.contains("<intent-filter"))
    }

    @Test
    fun `side panes have no deep-link launcher assistant or pending-intent entry point`() {
        val sidePanes = codeOnly(mainSource("java/com/jeffers/phonediary/guard/SidePanes.kt"))
        assertFalse(sidePanes.contains("Intent("))
        assertFalse(sidePanes.contains("PendingIntent"))
        assertFalse(sidePanes.contains("startActivity"))
        assertFalse(sidePanes.contains("startService"))
        assertFalse(sidePanes.contains("notify("))
    }

    @Test
    fun `every side-pane execution callback enters the restriction gate`() {
        val service = codeOnly(mainSource("java/com/jeffers/phonediary/guard/AppGuardService.kt"))
        assertTrue(service.contains("onEnforce = { pkg -> enforce(pkg, allowWhileShowing = false) }"))
        assertFalse(
            "the SidePanes callback must not bypass AppGuardService.enforce",
            service.contains("onEnforce = { pkg -> block(pkg"),
        )
        val reconcileCalls = Regex("sidePanes\\.reconcile\\([^)]*\\)").findAll(service).toList()
        assertTrue("expected SidePanes reconciliation entry points", reconcileCalls.isNotEmpty())
        reconcileCalls.forEach { call ->
            assertTrue("reconciliation must use the restriction predicate: $call", call.value.contains("trackablePane"))
        }
    }

    @Test
    fun `the service subscribes to window-list changes`() {
        val config = moduleResFile("app", "xml/accessibility_service_config.xml").readText()
        assertTrue(
            "a pane added from the recent-apps button raises no window-state change",
            config.contains("typeWindowsChanged"),
        )
        assertFalse(config.contains("typeWindowContentChanged"))
    }

    @Test
    fun `both pane events reconcile and the state change still enforces`() {
        val service = codeOnly(mainSource("java/com/jeffers/phonediary/guard/AppGuardService.kt"))
        assertTrue(service.contains("AccessibilityEvent.TYPE_WINDOWS_CHANGED"))
        assertTrue(service.contains("AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED"))
        // The pane filter is the one answer, not a local rule.
        assertTrue(service.contains("PaneScope.watch("))
        // Enforcement is not conditional on usage collection anywhere in the service: the
        // category gate that caused this P0 must not come back.
        assertFalse(
            "usage must not gate enforcement",
            service.contains("\"usage\" in policy.requiredCategories() && pkg in policy.rules()"),
        )
    }

    @Test
    fun `a block screen blocks only the app it names`() {
        BlockState.opened(VIDEO)
        assertTrue(BlockState.showing)
        assertEquals(VIDEO, BlockState.blockedPackage)

        BlockState.closed()
        assertFalse(BlockState.showing)
        assertNull(BlockState.blockedPackage)

        val service = codeOnly(mainSource("java/com/jeffers/phonediary/guard/AppGuardService.kt"))
        assertTrue(
            "enforcement must be suppressed for the blocked package only",
            service.contains("BlockState.showing && BlockState.blockedPackage == pkg"),
        )
    }

    private class Harness(
        var screen: List<String>,
    ) {
        val opened = mutableListOf<String>()
        val closed = mutableListOf<Pair<String, Boolean>>()
        val enforced = mutableListOf<String>()
        val eligible: (String) -> Boolean = { true }

        val panes =
            SidePanes(
                onScreen = { screen },
                onOpened = { pkg -> opened += pkg },
                onAccrue = { pkg, _, emit -> if (emit) closed += pkg to emit },
                onEnforce = { pkg -> enforced += pkg },
            )
    }

    private companion object {
        const val VIDEO = "com.example.video"
        const val GAME = "com.example.game"
        const val VIDEO_OWNER = "com.example.notes"
        const val SYSTEM_UI = "com.android.systemui"
    }
}
