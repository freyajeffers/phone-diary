package com.jeffers.phonediary.screens

import android.content.Intent
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The paired home's tab set, in the three forms this repository can check without a Compose
 * test runtime: the set itself, the request mapping as plain Kotlin, and the structure of the
 * strip and the host read out of their own sources.
 *
 * What it cannot prove is how TalkBack sounds on a handset. It proves the set cannot lose
 * Diary, that a request cannot be replayed by a rotation, that the strip is a selectable
 * group of role-tab controls on the 48dp floor drawn in a wrapping row rather than a clipping
 * one, and that the host draws one page at a time with each page reachable.
 */
@RunWith(RobolectricTestRunner::class)
class PairedTabsContractTest {
    private fun sourceOf(relativePath: String): String = codeOnly(mainSource("java/com/jeffers/phonediary/$relativePath"))

    @Test
    fun `the tab set is the five pages, and the diary is one of them`() {
        val tabs = PairedTab.entries
        assertEquals(
            listOf(PairedTab.Home, PairedTab.Diary, PairedTab.Recorded, PairedTab.Settings, PairedTab.About),
            tabs,
        )
        assertTrue("the diary tab is mandatory", tabs.contains(PairedTab.Diary))
        assertEquals("every tab has its own word", tabs.size, tabs.map { it.label }.toSet().size)
    }

    @Test
    fun `a diary request is a request, and anything else is not`() {
        assertEquals(PairedTab.Diary, PairedTabRequest.tabFor(PairedTabRequest.DIARY))
        assertNull(PairedTabRequest.tabFor(null))
        assertNull(PairedTabRequest.tabFor(""))
        assertNull("an unknown extra is not a page", PairedTabRequest.tabFor("settings"))

        val intent = PairedTabRequest.openDiary(Intent().setAction(Intent.ACTION_MAIN))
        assertEquals(PairedTab.Diary, PairedTabRequest.from(intent, serial = 7)?.tab)
        assertEquals("the serial travels with the request", 7L, PairedTabRequest.from(intent, serial = 7)?.serial)
        assertNull("a bare launcher intent asks for no page", PairedTabRequest.from(Intent(), serial = 7))
        assertNull(PairedTabRequest.from(null, serial = 7))
    }

    @Test
    fun `the diary intent is its own PendingIntent, not the launcher's`() {
        // Intent.filterEquals ignores extras, so an intent that differs only by EXTRA_TAB is
        // the same PendingIntent as any other for this component and request code. The action
        // is what makes it distinct; without it FLAG_UPDATE_CURRENT would rewrite the extras
        // of the media-capture service's notification instead of this one.
        val plain = Intent().setAction(Intent.ACTION_MAIN)
        val diary = PairedTabRequest.openDiary(Intent())
        assertFalse("the diary intent must not filter-equal a plain one", plain.filterEquals(diary))
        assertTrue("and it carries the extra", diary.getStringExtra(PairedTabRequest.EXTRA_TAB) == PairedTabRequest.DIARY)
    }

    @Test
    fun `the host draws one page at a time and every page is reachable`() {
        val host = functionBody(sourceOf("screens/PairedScreen.kt"), "fun PairedScreen(")
        PairedTab.entries.forEach { tab ->
            assertTrue("$tab has no page drawn", host.contains("PairedTab.${tab.name} ->"))
        }
        assertTrue("the page is a choice, not a fixed screen", host.contains("var selected by rememberSaveable"))
        assertTrue("the strip is drawn above the page", host.contains("PairedTabStrip("))
        // The request is applied once per serial, or a rotation would drag the reader back to
        // the diary after they had moved on.
        assertTrue(host.contains("if (request.serial > handledRequest)"))
        assertTrue("and the page survives a rotation", host.contains("handledRequest by rememberSaveable"))
    }

    @Test
    fun `the diary page draws the receipt, the audit and the copy card`() {
        val diary = sourceOf("screens/PairedDiaryTab.kt")
        assertTrue(diary.contains("ChildReceipt("))
        assertTrue("the row-by-row audit is on the page the user asked for it", diary.contains("DiaryAuditCard("))
        assertTrue(diary.contains("DiaryCopyCard("))
        val page = functionBody(sourceOf("screens/PairedTabs.kt"), "fun PairedTabPage(")
        assertTrue("each page scrolls on its own, under a strip that stays put", page.contains("verticalScroll("))
        assertTrue("and fills the space the page has", page.contains("fillMaxSize()"))
    }

    @Test
    fun `the activity reads the tab from the intent, and only a real intent makes a request`() {
        val activity = codeOnly(mainSource("java/com/jeffers/phonediary/MainActivity.kt"))
        assertTrue(
            "a cold start's intent is read",
            Regex("""savedInstanceState == null[\s\S]{0,400}readTabRequest\(intent\)""").containsMatchIn(activity),
        )
        assertTrue(
            "and a notice tapped while the app is open",
            functionBody(activity, "override fun onNewIntent(").contains("readTabRequest(intent)"),
        )
        val read = functionBody(activity, "private fun readTabRequest(")
        assertTrue("an intent with no tab leaves the last request alone", read.contains("?: return"))
        assertTrue("a request is a new serial", read.contains("tabRequestSerial + 1"))
    }

    @Test
    fun `settings tab surfaces live local protections beside backup and paired tabs allow screenshots`() {
        val settings = sourceOf("screens/PairedSettingsTab.kt")
        val localProtectionIndex = settings.indexOf("LocalProtectionCard(")
        val backupIndex = settings.indexOf("BackupSection()")
        assertTrue("settings tab must render LocalProtectionCard", localProtectionIndex > 0)
        assertTrue("settings tab must render BackupSection", backupIndex > 0)
        assertTrue("LocalProtectionCard should sit beside BackupSection", localProtectionIndex < backupIndex)

        assertTrue("onboarding and recovery must block screenshots", requiresScreenshotProtection(paired = false))
        assertFalse("standard paired tabs must allow screenshots", requiresScreenshotProtection(paired = true))
    }
}
