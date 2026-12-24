package com.jeffers.phonediary

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R9-AN-09: the debug receiver that pairs a phone by broadcast is not open to
 * third-party apps.
 *
 * It has to stay exported for `adb shell am broadcast`, and the shell is not the only
 * app that can send a broadcast. Guarding it with android.permission.DUMP (a
 * signature|privileged permission the shell holds and an installed app does not) keeps
 * the harness working while refusing everyone else. The debug manifest is checked as
 * text because the release build does not contain it at all.
 */
class DebugReceiverPermissionTest {
    private fun debugManifest(): String = File("src/debug/AndroidManifest.xml").readText()

    private fun receiverDeclaration(): String {
        val manifest = debugManifest()
        val start = manifest.indexOf("android:name=\".debug.DebugPairReceiver\"")
        require(start >= 0) { "the debug manifest declares no DebugPairReceiver" }
        val open = manifest.lastIndexOf('<', start)
        val close = manifest.indexOf('>', start)
        return manifest.substring(open, close)
    }

    @Test
    fun `the debug pair receiver is guarded by a permission only the shell holds`() {
        val declaration = receiverDeclaration()
        assertTrue("the harness still needs it exported", declaration.contains("android:exported=\"true\""))
        assertTrue(
            "an exported debug receiver with no permission lets any installed app pair the phone",
            declaration.contains("android:permission=\"android.permission.DUMP\""),
        )
    }

    @Test
    fun `the release manifest does not carry the debug receiver`() {
        val manifest = mainSource("AndroidManifest.xml")
        assertFalse(manifest.contains("DebugPairReceiver"))
        assertFalse("nor a debug-only permission", manifest.contains("android.permission.DUMP"))
    }
}
