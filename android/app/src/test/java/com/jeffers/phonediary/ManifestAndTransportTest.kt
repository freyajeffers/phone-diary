package com.jeffers.phonediary

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R10-NET-01, R10-ADV1-02 and R10-A4-02, checked where they are declared.
 *
 * The manifest and the transport policy are the two places this sweep's decisions become
 * declarative: nothing at runtime can add `resizeableActivity="false"` to an activity, and a
 * `network_security_config` that names a user CA is a decision made once, in XML. A JVM test is
 * the only gate that reads them without a device — and `aapt2` on a built APK is the only thing
 * that can prove the merger kept them (see `tools/` and the release notes).
 */
class ManifestAndTransportTest {
    private fun manifest(): String = mainSource("AndroidManifest.xml")

    private fun lineOf(
        manifest: String,
        name: String,
    ): String {
        val start = manifest.indexOf("android:name=\"$name\"")
        require(start >= 0) { "the manifest declares no $name" }
        val end = manifest.indexOf('>', start)
        return manifest.substring(start, end)
    }

    @Test
    fun `the app declares a transport policy`() {
        assertTrue(
            "without this attribute the platform applies its own default, which permits user CAs",
            manifest().contains("android:networkSecurityConfig=\"@xml/network_security_config\""),
        )
    }

    @Test
    fun `the shipped transport policy permits no cleartext and trusts system CAs only`() {
        val policy = mainSource("res/xml/network_security_config.xml")
        assertTrue(policy.contains("cleartextTrafficPermitted=\"false\""))
        assertTrue(policy.contains("<certificates src=\"system\" />"))
        assertFalse(policy.contains("<certificates src=\"user\" />"))
    }

    @Test
    fun `only the debug variant permits cleartext, and only to the developer stack`() {
        val debug = File("src/debug/res/xml/network_security_config.xml")
        assertTrue("the debug override is what keeps the local stack usable", debug.isFile)
        val policy = debug.readText()
        // The base config stays strict; the exemption is a domain list, not a global switch.
        assertTrue(policy.contains("<base-config cleartextTrafficPermitted=\"false\">"))
        assertTrue(policy.contains("10.0.2.2"))
        assertFalse(policy.contains("<base-config cleartextTrafficPermitted=\"true\">"))
    }

    @Test
    fun `the two screens a child can be trapped on cannot be resized`() {
        // A resizable block screen can be dragged out of the way on a foldable or in split
        // screen; a resizable main screen can be shrunk to a strip (R10-ADV1-02).
        listOf(".MainActivity", ".guard.BlockActivity").forEach { activity ->
            val declaration = lineOf(manifest(), activity)
            assertTrue("$activity must set resizeableActivity=false", declaration.contains("android:resizeableActivity=\"false\""))
        }
    }

    @Test
    fun `nothing writes the accessibility switch through a secure setting`() {
        // R10-ADV1-03: Android 13 ignores `setSecureSetting(ENABLED_ACCESSIBILITY_SERVICES)`
        // for a Device Owner. The write was tried, failed, and reported failure for months; the
        // sanctioned control is `setPermittedAccessibilityServices`, which the policy controller
        // applies and reads back.
        val offenders =
            allMainSources().filter { file ->
                val code = codeOnly(file.readText())
                code.contains("setSecureSetting(")
            }
        assertTrue("these files still write a secure setting: $offenders", offenders.isEmpty())

        val controller = mainSource("java/com/jeffers/phonediary/admin/DeviceOwnerPolicyController.kt")
        assertTrue(
            "the controller has to ask for the locks, or the module that implements them is dead code",
            controller.contains("SystemAccessLocks.applyAccessibility"),
        )
        assertTrue(controller.contains("SystemAccessLocks.applyInputMethods"))

        val locks = codeOnly(mainSource("java/com/jeffers/phonediary/admin/SystemAccessLocks.kt"))
        assertTrue(locks.contains("setPermittedAccessibilityServices"))
        assertTrue(locks.contains("setPermittedInputMethods"))
        // And the lock is not "ours alone": a permitted list that dropped TalkBack would be an
        // accessibility control that switches accessibility off, so what is already enabled
        // and what the image ships stay permitted.
        assertTrue(locks.contains("setOf(ownPackage) + enabledPackages + systemPackages"))
    }

    @Test
    fun `the sensitive windows ask not to appear in recents`() {
        val secureWindow = mainSource("java/com/jeffers/phonediary/security/SecureWindow.kt")
        assertTrue(secureWindow.contains("setRecentsScreenshotEnabled(false)"))
        // And the dialogs inside those screens defend their own window, which the activity's
        // decor view does not reach (R10-A4-02).
        val dialogs = mainSource("java/com/jeffers/phonediary/screens/SecureDialogs.kt")
        assertTrue(dialogs.contains("SecureFlagPolicy.SecureOn"))
        assertTrue(dialogs.contains("SecureWindow.apply(window)"))
    }

    @Test
    fun `every dialog in the app defends its own window (R12-AN-02)`() {
        // A Material dialog is a second window: FLAG_SECURE, hide-overlay and
        // filterTouchesWhenObscured on the activity's decor view do not reach it. Each
        // AlertDialog therefore has to carry the dialog properties and apply the window
        // defences inside its own composition — and a new dialog that forgets them fails
        // here rather than in a red-team report.
        val dialogs =
            allMainSources().filter { file ->
                Regex("\\bAlertDialog\\s*[({]").containsMatchIn(codeOnly(file.readText()))
            }
        assertTrue("the app must have at least one dialog for this test to mean anything", dialogs.isNotEmpty())
        dialogs.forEach { file ->
            val code = codeOnly(file.readText())
            val properties = Regex("\\bsecureDialogProperties\\s*\\(").findAll(code).count()
            val windows = Regex("\\bSecureDialogWindow\\s*\\(").findAll(code).count()
            val declared = Regex("\\bAlertDialog\\s*\\(").findAll(code).count()
            assertTrue(
                "${file.name}: $declared AlertDialog(s) need properties = secureDialogProperties()",
                properties >= declared,
            )
            assertTrue(
                "${file.name}: $declared AlertDialog(s) need SecureDialogWindow() inside the dialog",
                windows >= declared,
            )
        }
    }

    @Test
    fun `live activities opt out of screenshots and obscured touches`() {
        val main = codeOnly(mainSource("java/com/jeffers/phonediary/MainActivity.kt"))
        val mainScreen = codeOnly(mainSource("java/com/jeffers/phonediary/screens/MainScreen.kt"))
        val secureWindow = codeOnly(mainSource("java/com/jeffers/phonediary/security/SecureWindow.kt"))
        val block = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))
        val wipeCancel = codeOnly(mainSource("java/com/jeffers/phonediary/admin/WipeCancelActivity.kt"))
        val policyCompliance = codeOnly(mainSource("java/com/jeffers/phonediary/admin/PolicyComplianceActivity.kt"))
        val provisioningMode = codeOnly(mainSource("java/com/jeffers/phonediary/admin/GetProvisioningModeActivity.kt"))
        val graduationExport = codeOnly(mainSource("java/com/jeffers/phonediary/admin/GraduationExportActivity.kt"))

        assertTrue(manifest().contains("android.permission.HIDE_OVERLAY_WINDOWS"))
        assertTrue(main.contains("SecureWindow.apply(this, secure = false)"))
        assertTrue(main.contains("SecureWindow.setScreenshotProtection("))
        assertTrue(mainScreen.contains("requiresScreenshotProtection("))
        assertTrue(mainScreen.contains("onScreenshotProtectionChange("))
        assertTrue(block.contains("SecureWindow.apply(this, secure = true)"))
        assertTrue(wipeCancel.contains("SecureWindow.apply(this, secure = true)"))
        assertTrue(policyCompliance.contains("SecureWindow.apply(this, secure = true)"))
        assertTrue(provisioningMode.contains("SecureWindow.apply(this, secure = true)"))
        assertTrue(graduationExport.contains("SecureWindow.apply(this, secure = true)"))
        assertTrue(mainSource("java/com/jeffers/phonediary/screens/TransferBackupFlow.kt").contains("SecureDialogWindow()"))
        assertTrue(secureWindow.contains("filterTouchesWhenObscured = true"))
        assertTrue(secureWindow.contains("setHideOverlayWindows(true)"))
        assertTrue(secureWindow.contains("clearFlags(WindowManager.LayoutParams.FLAG_SECURE)"))
    }

    @Test
    fun `the boot receiver is not exported to other apps (R12-AN-09)`() {
        // BOOT_COMPLETED is a protected broadcast: the system delivers it to a non-exported
        // receiver, so exporting the component would only make it reachable by anything
        // else that knows its name.
        val receiver = lineOf(manifest(), ".guard.ScreenStateReceiver")
        assertTrue(
            "ScreenStateReceiver must not be exported: $receiver",
            receiver.contains("android:exported=\"false\""),
        )
    }

    @Test
    fun `the screen-text collector consults the local gate before the policy`() {
        val guard = mainSource("java/com/jeffers/phonediary/guard/AppGuardService.kt")
        val body = codeOnly(guard)
        val gate = body.indexOf("CollectionGate.allows(\"screen_text\")")
        val capture = body.indexOf("ScreenText.Gatherer()")
        assertTrue("the guard must ask the gate", gate > 0)
        assertTrue("the gate must be asked before anything is read", gate < capture)
    }
}
