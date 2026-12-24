package com.jeffers.phonediary.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The install receiver deletes the staged APK on every outcome, so it must only ever
 * delete inside the updater's own tree (R9-UP-05).
 *
 * The path arrives as an intent extra, and an intent extra is not a capability: a
 * broadcast can carry `../../files/diary.db` and a bare `File(it).delete()` would obey
 * it. These cases pin the containment rule itself, so they run without a Context.
 */
class SelfUpdateInstallPathTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var base: File
    private lateinit var updates: File
    private lateinit var legacy: File

    private fun setUp() {
        base = temporary.newFolder("data")
        updates = File(base, "no_backup/updates").apply { mkdirs() }
        legacy = File(base, "cache/fdroid_updates").apply { mkdirs() }
    }

    private fun containable(path: String?) = SelfUpdateInstallReceiver.containedInstallPath(path, updates, legacy)

    @Test
    fun `a staged archive inside the updater tree is deletable`() {
        setUp()
        val staged = File(updates, "com.jeffers.phonediary/fdroid-public/2026122301/0123456789abcdef.apk")
        staged.parentFile!!.mkdirs()
        staged.writeText("apk")
        assertEquals(staged.canonicalFile, containable(staged.path))
    }

    @Test
    fun `a traversal out of the tree is refused`() {
        setUp()
        val secret =
            File(base, "files/diary.db").apply {
                parentFile!!.mkdirs()
                writeText("diary")
            }
        assertNull("a relative escape must not resolve to a deletable path", containable("$updates/../../../files/diary.db"))
        assertNull(containable(secret.path))
        assertEquals("and the file is still there", "diary", secret.readText())
    }

    @Test
    fun `the legacy cache directory stays deletable while it is swept`() {
        setUp()
        // The pre-R12-AN-04 build staged under cacheDir/fdroid_updates, and the receiver
        // may still be handed one of those paths during the upgrade that migrates it.
        val old = File(legacy, "update-2026122301.apk").apply { writeText("apk") }
        assertEquals(old.canonicalFile, containable(old.path))
    }

    @Test
    fun `a sibling that merely shares the prefix is not inside`() {
        setUp()
        val sibling =
            File("$updates-evil/x.apk").apply {
                parentFile!!.mkdirs()
                writeText("apk")
            }
        assertNull(containable(sibling.path))
    }

    @Test
    fun `a blank or missing path is refused`() {
        setUp()
        assertNull(containable(null))
        assertNull(containable(""))
        assertNull(containable("   "))
        assertNull(containable(File(updates, "not-there.apk").path))
    }

    @Test
    fun `a directory inside the tree is not an APK and is not deleted`() {
        setUp()
        val directory = File(updates, "com.jeffers.phonediary").apply { mkdirs() }
        assertNull(containable(directory.path))
    }
}
