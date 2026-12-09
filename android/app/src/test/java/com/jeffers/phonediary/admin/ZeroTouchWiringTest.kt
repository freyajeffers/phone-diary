package com.jeffers.phonediary.admin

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

    private fun source(moduleRelative: String): String = File("../$moduleRelative").readText()
}
