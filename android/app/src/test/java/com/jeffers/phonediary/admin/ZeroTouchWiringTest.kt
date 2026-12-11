package com.jeffers.phonediary.admin

import com.jeffers.phonediary.codeOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The wiring: which screens hand a QR to the handler, and that the hand-off bridge is
 * installed before any of them can run.
 *
 * These are source assertions because the repo has no Robolectric and no Compose test
 * runtime — `PolicyComplianceActivity` is started by the platform's setup wizard, which no
 * JVM test can drive, and a missing call there is invisible until a factory-reset phone
 * finishes provisioning into a portal that shows no device. Reading the call site is the
 * strongest check available without a handset, and it is the same technique the repo
 * already uses for Compose structure.
 */
class ZeroTouchWiringTest {
    private val compliance = source("feature-admin/src/main/java/com/jeffers/phonediary/admin/PolicyComplianceActivity.kt")
    private val adminReceiver = source("feature-admin/src/main/java/com/jeffers/phonediary/admin/PhoneDiaryAdmin.kt")
    private val handler = source("feature-admin/src/main/java/com/jeffers/phonediary/admin/ZeroTouchEnrollmentHandler.kt")
    private val application = source("app/src/main/java/com/jeffers/phonediary/PhoneDiaryApplication.kt")

    @Test
    fun `the policy-compliance step hands its extras to the handler`() {
        assertEquals(
            true,
            compliance.contains("ZeroTouchEnrollmentHandler.acceptIntent(this, intent)"),
        )
        // Before it finishes: the activity is finished in the same method, so a call after
        // it would be a call that never happens.
        assertEquals(
            true,
            compliance.indexOf("acceptIntent") < compliance.indexOf("finish()"),
        )
    }

    @Test
    fun `the compatibility path hands the same bundle to the same handler`() {
        val provisioning = adminReceiver.indexOf("override fun onProfileProvisioningComplete")
        val accept = adminReceiver.indexOf("ZeroTouchEnrollmentHandler.acceptIntent(context, intent)")
        assertTrue("the receiver delegates", accept > provisioning)
        // The baseline hardening still runs: the hand-off is additive, not a replacement.
        assertTrue(adminReceiver.indexOf("applyBaseline(context)", accept) > accept)
    }

    @Test
    fun `the app installs the bridge the handler needs`() {
        assertEquals(true, application.contains("ZeroTouchHandoff.install("))
        assertEquals(true, application.contains("ZeroTouchPairWorker.handoff"))
    }

    @Test
    fun `the handler never writes the token anywhere`() {
        // The only representation that may cross a log or an exception message is the
        // field name. `bundle.token` must not appear in this file at all.
        assertEquals(false, handler.contains(".token"))
        assertTrue(handler.contains("parsed.reason.name"))
        assertTrue(handler.contains("parsed.field"))
    }

    @Test
    fun `a QR that is wrong is recorded, not crashed`() {
        // Provisioning runs before the app has anywhere to put an error dialog: an
        // exception here is a setup wizard that cannot continue.
        assertEquals(false, handler.contains("throw "))
        assertTrue(handler.contains("runCatching"))
    }

    @Test
    fun `the disclosure is drawn and waits to be continued`() {
        val code = codeOnly(compliance)
        assertTrue(
            "the policy-compliance step must draw the disclosure, not answer and vanish",
            code.contains("R.layout.activity_policy_compliance"),
        )
        assertTrue("the graduation date is shown", code.contains("R.id.policy_graduation"))
        assertTrue("the QR's outcome is shown", code.contains("R.id.policy_pairing_state"))
        // Nothing finishes on its own any more: the only finish is behind the button, so a
        // child cannot be walked past the screen that tells them what their family can see.
        assertTrue(
            "the only way out is the Continue button",
            code.contains("setOnClickListener") && code.indexOf("setOnClickListener") < code.indexOf("finish()"),
        )
    }

    @Test
    fun `the staged token is written synchronously and its address re-checked`() {
        val store = source("core-security/src/main/java/com/jeffers/phonediary/security/ZeroTouchStore.kt")
        val stage = codeOnly(store).substringAfter("fun stage(").substringBefore("fun stagedAtMillis")
        assertTrue("stage() must commit, not queue a write the process may outlive", stage.contains(".commit()"))
        assertEquals(false, stage.contains(".apply()"))

        val worker = source("app/src/main/java/com/jeffers/phonediary/pairing/ZeroTouchPairWorker.kt")
        val spend = codeOnly(worker)
        assertTrue(
            "the backend is re-checked at the point of use, not only when the square was scanned",
            spend.contains("namesCompiledBackend()"),
        )
        assertTrue(
            "the check happens before the token is redeemed",
            spend.indexOf("namesCompiledBackend()") < spend.indexOf("redeemAndPair("),
        )
    }

    private fun source(moduleRelative: String): String = File("../$moduleRelative").readText()
}
