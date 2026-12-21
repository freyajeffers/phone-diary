package com.jeffers.phonediary.guard

import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.data.PauseScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W10-02: the windows the guard can see, and the Wi-Fi-only tablet it has to run on.
 *
 * Two jobs. [VisibleWindows] is the multi-window rule — which windows count as apps, in what
 * order, and which can never be a child's app — and every branch is a bypass if it is
 * wrong. The Robolectric half is the plan's "missing-telephony unit suite, 0 NPEs": a
 * tablet with no dialer must resolve to an empty exemption set without throwing, and a pause
 * must still leave the emergency list reachable through the fixed fallback.
 */
@RunWith(RobolectricTestRunner::class)
class VisibleWindowsTest {
    private val excluded = setOf("com.jeffers.phonediary", "com.android.systemui", "com.android.launcher3")

    private fun window(
        pkg: String?,
        type: Int = VisibleWindows.TYPE_APPLICATION,
        layer: Int = 0,
    ) = GuardWindow(packageName = pkg, type = type, layer = layer)

    @Test
    fun `a split screen reports both panes, nearest the child first`() {
        val packages =
            VisibleWindows.packages(
                listOf(
                    window("com.android.chrome", layer = 1),
                    window("org.example.video", layer = 2),
                ),
                excluded = emptySet(),
            )
        assertEquals(listOf("org.example.video", "com.android.chrome"), packages)
    }

    @Test
    fun `only application windows count`() {
        // 3 is the input method, 2 is a system window: neither is an app the child chose, and
        // counting them would accrue usage against a package that is not in use.
        val packages =
            VisibleWindows.packages(
                listOf(
                    window("com.android.chrome", layer = 1),
                    window("com.example.keyboard", type = 3, layer = 2),
                    window("com.android.systemui", type = 2, layer = 3),
                ),
                excluded = excluded,
            )
        assertEquals(listOf("com.android.chrome"), packages)
    }

    @Test
    fun `the service's own windows and the launcher are never a child's app`() {
        val packages =
            VisibleWindows.packages(
                listOf(
                    window("com.jeffers.phonediary", layer = 3),
                    window("com.android.launcher3", layer = 2),
                    window("com.android.chrome", layer = 1),
                ),
                excluded = excluded,
            )
        assertEquals(listOf("com.android.chrome"), packages)
    }

    @Test
    fun `a window with no package is skipped rather than named empty`() {
        val packages =
            VisibleWindows.packages(
                listOf(window(null, layer = 2), window("", layer = 1), window("com.android.chrome", layer = 0)),
                excluded = emptySet(),
            )
        assertEquals(listOf("com.android.chrome"), packages)
    }

    @Test
    fun `post Home window recheck waits 300 milliseconds`() {
        assertEquals(300L, VisibleWindows.POST_HOME_RECHECK_DELAY_MILLIS)
    }

    @Test
    fun `a window list still ignores non-application windows after delayed recheck`() {
        val packages =
            VisibleWindows.packages(
                listOf(window("com.example.overlay", type = 2038), window("com.example.notes")),
                excluded = emptySet(),
            )
        assertEquals(listOf("com.example.notes"), packages)
    }

    @Test
    fun `a package with two windows is one entry`() {
        val packages =
            VisibleWindows.packages(
                listOf(window("com.android.chrome", layer = 2), window("com.android.chrome", layer = 1)),
                excluded = emptySet(),
            )
        assertEquals(listOf("com.android.chrome"), packages)
    }

    @Test
    fun `the focused package is reported as beside, not among, the panes`() {
        val windows = listOf(window("com.android.chrome", layer = 2), window("org.example.video", layer = 1))
        assertEquals(
            listOf("org.example.video"),
            VisibleWindows.beside(windows, focused = "com.android.chrome", excluded = emptySet()),
        )
        // A focus that is not an application window (an overlay that took focus) leaves both
        // panes counted, which is the truth: both are on screen.
        assertEquals(
            listOf("com.android.chrome", "org.example.video"),
            VisibleWindows.beside(windows, focused = "com.android.systemui", excluded = excluded),
        )
    }

    @Test
    @Config(qualifiers = "sw800dp-w1024dp-h768dp-mdpi")
    fun `a tablet with no telephony resolves no dialer and does not throw`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        // Robolectric has no ACTION_DIAL handler and no telecom dialer: the image a Wi-Fi
        // tablet presents. The resolution must answer with an empty set rather than an NPE
        // from a null defaultDialerPackage.
        val resolved = DialerPackages.resolve(context)
        assertTrue("a tablet has no dialer to exempt", resolved.isEmpty())
    }

    @Test
    @Config(qualifiers = "sw800dp-w1024dp-h768dp-mdpi")
    fun `a pause on a tablet still leaves the emergency list reachable`() {
        val exempt = setOf("com.jeffers.phonediary", "com.android.systemui")
        val managed = setOf("com.android.chrome")
        // The fixed list is the fallback for exactly this device: resolution came back
        // empty, and a pause must not be able to make the phone app unreachable.
        assertFalse(PauseScope.shouldBlock("com.android.dialer", PauseScope.ALL, managed, exempt, emptySet()))
        assertFalse(PauseScope.shouldBlock("com.android.phone", PauseScope.ALL, managed, exempt, emptySet()))
        assertTrue(PauseScope.shouldBlock("com.android.chrome", PauseScope.ALL, managed, exempt, emptySet()))
    }

    @Test
    fun `an empty window list is not an error`() {
        assertEquals(emptyList<String>(), VisibleWindows.packages(emptyList(), excluded))
        assertEquals(emptyList<String>(), VisibleWindows.beside(emptyList(), "com.android.chrome", excluded))
    }
}
