package com.jeffers.phonediary.data

import android.content.Intent
import com.jeffers.phonediary.apps.AppBroadcast
import com.jeffers.phonediary.apps.AppInventory
import com.jeffers.phonediary.apps.AppLabels
import com.jeffers.phonediary.backup.BackupCrypto
import com.jeffers.phonediary.backup.BackupScratch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * The measurement and housekeeping bugs behind W01-08, pinned where they can be read.
 *
 * Four failures that a device test cannot show and a screenshot cannot explain: a day
 * whose bounds came from the wrong clock, an inventory fingerprint that ignored the only
 * field a parent reads, an update that arrived as three events, and an export that
 * emptied the chosen file before it knew it could fill it. Each one is a pure decision
 * here, so each is a test rather than a manual check on a handset.
 */
class CapabilitiesUsageAndBackupUxTest {
    @get:Rule
    val temp = TemporaryFolder()

    // ---------------------------------------------------------------- usage window (T48)

    private fun bounds(
        now: String,
        zone: String = "America/Los_Angeles",
    ): UsageWindow.Bounds = UsageWindow.of(Instant.parse(now), ZoneId.of(zone))

    private fun resumed(
        packageName: String,
        at: String,
    ): UsageWindow.Event = UsageWindow.Event(packageName, Instant.parse(at).toEpochMilli(), UsageWindow.Kind.RESUMED)

    private fun paused(
        packageName: String,
        at: String,
    ): UsageWindow.Event = UsageWindow.Event(packageName, Instant.parse(at).toEpochMilli(), UsageWindow.Kind.PAUSED)

    private fun minutes(millis: Long): Long = TimeUnit.MILLISECONDS.toMinutes(millis)

    @Test
    fun `the day is the instant's own day, not the clock this code happens to run on`() {
        // 05:00 in Los Angeles on a day the clocks had already sprung forward, so a
        // day-start taken from the current offset (+01:00 by then) would be an hour
        // late. Midnight was still Pacific Standard Time.
        val window = bounds("2026-03-08T12:00:00Z")

        assertEquals("2026-03-08", window.localDate)
        assertEquals(Instant.parse("2026-03-08T08:00:00Z").toEpochMilli(), window.startMillis)
        assertEquals(Instant.parse("2026-03-08T12:00:00Z").toEpochMilli(), window.endMillis)
    }

    @Test
    fun `a phone east of UTC reports the day it is actually in`() {
        // 20:00 UTC is already the next morning in Tokyo; filing that usage under the
        // UTC date is the same bug as filing it under the wrong midnight.
        val window = bounds("2026-03-08T20:00:00Z", zone = "Asia/Tokyo")

        assertEquals("2026-03-09", window.localDate)
        assertEquals(Instant.parse("2026-03-08T15:00:00Z").toEpochMilli(), window.startMillis)
    }

    @Test
    fun `the last second before local midnight still belongs to that day`() {
        val window = bounds("2026-03-08T14:59:59Z", zone = "Asia/Tokyo")

        assertEquals("2026-03-08", window.localDate)
        assertEquals(Instant.parse("2026-03-07T15:00:00Z").toEpochMilli(), window.startMillis)
    }

    @Test
    fun `a day that loses an hour is twenty-three hours long and still starts at its midnight`() {
        val first = bounds("2026-03-08T12:00:00Z")
        val next = bounds("2026-03-09T12:00:00Z")

        assertEquals("2026-03-08", first.localDate)
        assertEquals("2026-03-09", next.localDate)
        assertEquals(
            "the day the clocks spring forward is shorter, not misaligned",
            23L,
            TimeUnit.MILLISECONDS.toHours(next.startMillis - first.startMillis),
        )
    }

    @Test
    fun `a day that gains an hour is twenty-five hours long`() {
        val first = bounds("2026-11-01T23:30:00Z")
        val next = bounds("2026-11-02T23:30:00Z")

        assertEquals("2026-11-01", first.localDate)
        assertEquals(Instant.parse("2026-11-01T07:00:00Z").toEpochMilli(), first.startMillis)
        assertEquals(
            "the day the clocks fall back is longer, and its start is the earlier offset",
            25L,
            TimeUnit.MILLISECONDS.toHours(next.startMillis - first.startMillis),
        )
    }

    @Test
    fun `a span inside the window is counted whole`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(resumed("com.example.app", "2026-03-08T09:00:00Z"), paused("com.example.app", "2026-03-08T09:30:00Z")),
                window,
            )

        assertEquals(30L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `a span that began before the window is credited only from the window's start`() {
        // The bug this replaces: a daily interval bucket rounded outwards reported the
        // whole span, so a child's "today" included time that was already yesterday's.
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    resumed("com.example.app", "2026-03-08T06:00:00Z"),
                    paused("com.example.app", "2026-03-08T09:00:00Z"),
                ),
                window,
            )

        assertEquals("only the part after midnight is today's", 60L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `a span still running at the reporting instant runs up to it and no further`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(resumed("com.example.app", "2026-03-08T11:00:00Z")),
                window,
            )

        assertEquals(60L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `a pause with no resume inside the window credits nothing`() {
        // The session began at a time this window cannot see. Counting from midnight
        // would invent hours nobody observed, which is worse than counting none.
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(paused("com.example.app", "2026-03-08T09:00:00Z")),
                window,
            )

        assertFalse("nothing was observed, so nothing is reported", totals.containsKey("com.example.app"))
    }

    @Test
    fun `two separate sessions of one app are summed`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    resumed("com.example.app", "2026-03-08T09:00:00Z"),
                    paused("com.example.app", "2026-03-08T09:10:00Z"),
                    resumed("com.example.app", "2026-03-08T11:00:00Z"),
                    paused("com.example.app", "2026-03-08T11:20:00Z"),
                ),
                window,
            )

        assertEquals(30L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `a second resume without a pause is the same session, not two`() {
        // Opening a second activity in the same app resumes it again; counting both
        // starts would credit the app twice for one stretch in front of the child.
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    resumed("com.example.app", "2026-03-08T09:00:00Z"),
                    resumed("com.example.app", "2026-03-08T09:30:00Z"),
                    paused("com.example.app", "2026-03-08T10:00:00Z"),
                ),
                window,
            )

        assertEquals(60L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `events are read in time order whatever order they arrive in`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    paused("com.example.app", "2026-03-08T09:30:00Z"),
                    resumed("com.example.app", "2026-03-08T09:00:00Z"),
                ),
                window,
            )

        assertEquals(30L, minutes(totals.getValue("com.example.app")))
    }

    @Test
    fun `no app is credited more time than the window contains`() {
        val window = bounds("2026-03-08T12:00:00Z")
        val totals =
            UsageWindow.foregroundMillis(
                listOf(
                    // A resume from the previous evening, and one stamped after `now`:
                    // neither may push the total outside [startOfDay, now].
                    resumed("com.example.app", "2026-03-07T18:00:00Z"),
                    resumed("com.other.app", "2026-03-08T13:00:00Z"),
                ),
                window,
            )

        val windowMillis = window.endMillis - window.startMillis
        assertTrue(
            "each app is bounded by the window: $totals",
            totals.values.all { it in 0..windowMillis },
        )
    }

    // ------------------------------------------------------- inventory fingerprint (T51)

    private fun entry(
        packageName: String = "com.example.app",
        label: String = "Example",
        versionName: String = "1.0",
        isSystem: Boolean = false,
    ): AppInventory.Entry = AppInventory.Entry(packageName, label, versionName, isSystem)

    @Test
    fun `an app renamed on the phone changes the inventory fingerprint`() {
        // The label is the only field a parent reads, and the one the fingerprint used
        // to ignore: renaming an app left the portal showing the old name forever.
        val before = AppInventory.fingerprint(listOf(entry(label = "Photos")))
        val after = AppInventory.fingerprint(listOf(entry(label = "Google Photos")))

        assertNotEquals("a renamed app must be re-sent", before, after)
    }

    @Test
    fun `an unchanged inventory keeps its fingerprint`() {
        val once = AppInventory.fingerprint(listOf(entry(), entry("com.example.two", "Two")))
        val twice = AppInventory.fingerprint(listOf(entry(), entry("com.example.two", "Two")))

        assertEquals("an unchanged list must not be uploaded every cycle", once, twice)
    }

    @Test
    fun `the fields that already counted still count`() {
        val base = AppInventory.fingerprint(listOf(entry()))

        assertNotEquals(base, AppInventory.fingerprint(listOf(entry(packageName = "com.example.other"))))
        assertNotEquals(base, AppInventory.fingerprint(listOf(entry(versionName = "2.0"))))
        assertNotEquals(base, AppInventory.fingerprint(listOf(entry(isSystem = true))))
    }

    // ------------------------------------------------------- package broadcasts (T59)

    private fun kinds(vararg broadcasts: Pair<String, Boolean>): List<AppBroadcast.Kind> =
        broadcasts.mapNotNull { (action, replacing) -> AppBroadcast.kindOf(action, replacing) }

    @Test
    fun `an update is one event, not three`() {
        // The system sends an update as removal + addition + replacement, all flagged
        // as replacing. Recording the halves produced two APP_UPDATED rows and one
        // APP_UNINSTALLED for an app that never left the phone.
        val replaced =
            kinds(
                Intent.ACTION_PACKAGE_REMOVED to true,
                Intent.ACTION_PACKAGE_ADDED to true,
                Intent.ACTION_PACKAGE_REPLACED to true,
            )

        assertEquals(listOf(AppBroadcast.Kind.UPDATED), replaced)
        assertEquals("APP_UPDATED", replaced.single().eventType)
    }

    @Test
    fun `a fresh install is an install`() {
        assertEquals(listOf(AppBroadcast.Kind.INSTALLED), kinds(Intent.ACTION_PACKAGE_ADDED to false))
        assertEquals("APP_INSTALLED", AppBroadcast.Kind.INSTALLED.eventType)
    }

    @Test
    fun `a real uninstall is an uninstall`() {
        assertEquals(listOf(AppBroadcast.Kind.UNINSTALLED), kinds(Intent.ACTION_PACKAGE_REMOVED to false))
        assertEquals("APP_UNINSTALLED", AppBroadcast.Kind.UNINSTALLED.eventType)
    }

    @Test
    fun `a replacement broadcast is an update whether or not the flag is set`() {
        assertEquals(listOf(AppBroadcast.Kind.UPDATED), kinds(Intent.ACTION_PACKAGE_REPLACED to false))
        assertEquals(listOf(AppBroadcast.Kind.UPDATED), kinds(Intent.ACTION_PACKAGE_REPLACED to true))
    }

    @Test
    fun `a broadcast about something else is not an app event`() {
        assertEquals(emptyList<AppBroadcast.Kind>(), kinds("android.intent.action.SCREEN_ON" to false))
        assertEquals(emptyList<AppBroadcast.Kind>(), kinds("" to false))
    }

    // ------------------------------------------------------------ app labels (T59)

    @Test
    fun `an uninstall keeps the name the app had`() {
        // After the removal the package manager has nothing to answer with, so the
        // label has to come from the inventory that was uploaded earlier.
        assertEquals(
            "Photos",
            AppLabels.resolve("com.google.android.apps.photos", null, "Photos"),
        )
    }

    @Test
    fun `an installed app is named by the package manager, not by memory`() {
        assertEquals("Photos (beta)", AppLabels.resolve("com.example.app", "Photos (beta)", "Photos"))
    }

    @Test
    fun `a package never inventoried is at least named truthfully`() {
        assertEquals("com.example.app", AppLabels.resolve("com.example.app", null, null))
    }

    @Test
    fun `a blank label is not a name`() {
        assertEquals("com.example.app", AppLabels.resolve("com.example.app", "  ", ""))
    }

    @Test
    fun `remembered labels cannot collide with the inventory's own bookkeeping`() {
        val remembered = AppLabels.remembered(listOf(entry("com.example.app", "Example")))

        assertEquals(setOf("label:com.example.app"), remembered.keys)
        assertFalse(
            "the cache shares a preferences file with the upload bookkeeping",
            remembered.keys.any { it == "fingerprint" || it == "sent_at" },
        )
    }

    // --------------------------------------------------------- backup scratch (T58)

    @Test
    fun `a scratch file does not outlive its export`() {
        val dir = BackupScratch.directory(temp.root)
        val seen =
            BackupScratch.withFile(dir, "export", 1_000L) { file ->
                file.writeBytes(byteArrayOf(1, 2, 3))
                assertTrue("the container is built in the scratch file", file.isFile)
                file
            }

        assertFalse("no scratch file may be left behind", seen.exists())
        assertEquals(0, dir.listFiles().orEmpty().size)
    }

    @Test
    fun `a scratch file is removed even when sealing fails`() {
        val dir = BackupScratch.directory(temp.root)
        var path: File? = null

        try {
            BackupScratch.withFile(dir, "export", 1_000L) { file ->
                path = file
                error("the payload did not encode")
            }
            fail("the failure must reach the caller")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("did not encode"))
        }

        assertFalse("a failed export must not leave its scratch file", path!!.exists())
    }

    @Test
    fun `an abandoned scratch file is swept and a fresh one is left alone`() {
        val dir = BackupScratch.directory(temp.root)
        assertTrue(dir.mkdirs())
        val now = 10 * BackupScratch.MAX_AGE_MILLIS
        val abandoned = scratchIn(dir, "export-1", now - 2 * BackupScratch.MAX_AGE_MILLIS)
        val inFlight = scratchIn(dir, "export-2", now - 1_000L)
        val notOurs =
            File(dir, "something-else.txt").apply {
                writeBytes(byteArrayOf(9))
                setLastModified(0)
            }

        assertEquals("only the abandoned scratch file is debris", 1, BackupScratch.sweep(dir, now))
        assertFalse(abandoned.exists())
        assertTrue("an export in flight must keep its file", inFlight.exists())
        assertTrue("nothing this object did not write is ever deleted", notOurs.exists())
    }

    @Test
    fun `sweeping a directory that was never created is not a failure`() {
        assertEquals(0, BackupScratch.sweep(File(temp.root, "never-written"), 1_000L))
    }

    private fun scratchIn(
        dir: File,
        token: String,
        modifiedAt: Long,
    ): File =
        File(dir, "$token${BackupScratch.SUFFIX}").apply {
            writeBytes(byteArrayOf(1))
            setLastModified(modifiedAt)
        }

    // ------------------------------------------------------- import error text (T58)

    @Test
    fun `a refusal written for the person is passed through unchanged`() {
        // By the time a payload is refused the code has been spent; replacing this with
        // a generic sentence would hide the half that says a parent must issue a new one.
        val spoken = BackupCrypto.NotBackup("That file is empty. Nothing was used.")

        assertEquals("That file is empty. Nothing was used.", ErrorText.forImport(spoken))
    }

    @Test
    fun `every server refusal on the import path has a sentence of its own`() {
        val sentences =
            ApiError.entries.map { error ->
                ErrorText.forImport(ApiException(error, "PT${error.name}"))
            }

        assertEquals("each refusal needs text of its own", ApiError.entries.size, sentences.toSet().size)
        assertTrue("a sentence must explain, not label", sentences.all { it.length > 25 })
    }

    @Test
    fun `an import sentence never leaks the server's vocabulary`() {
        for (error in ApiError.entries) {
            val text = ErrorText.forImport(ApiException(error, "PT400 ${error.name}"))
            for (leak in listOf("PT4", "NOT_FOUND", "CONFLICT", "VALIDATION", "ApiException")) {
                assertFalse("$error leaked $leak: $text", text.contains(leak))
            }
        }
    }

    @Test
    fun `a platform failure is not shown raw`() {
        val text = ErrorText.forImport(RuntimeException("open failed: ENOENT (No such file or directory)"))

        assertFalse("a filesystem message is not a sentence for a parent", text.contains("ENOENT"))
        assertTrue(text.contains("try again", ignoreCase = true))
    }
}
