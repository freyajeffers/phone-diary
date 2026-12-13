package com.jeffers.phonediary.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * "Not yet" is not "broken" (R9-UP-03).
 *
 * A Device Owner installs for the family, so the repository's signature only says the maintainer
 * published the bytes. When the signed policy has not pinned them, the honest answer is that the
 * update is waiting for a parent — and that answer has to survive three separate places or the
 * child is told the wrong thing: the installer must return before it downloads anything and
 * without spending the two-strike budget that exists for genuinely broken updates, the receipt
 * must be a word the phone and the server both know, and every surface that renders an attempt
 * must have something to say for it.
 *
 * The install path needs a Context, so the contract is asserted against its own source, the same
 * way this repository proves the accessibility and backup contracts. What is *not* asserted from
 * source — the gate's matching rules — lives in `PackageReleaseGateTest` as behaviour.
 */
class SelfUpdateGateNoticeTest {
    private val installer = File(MAIN + "update/SelfUpdateInstaller.kt").readText()

    @Test
    fun `a policy refusal is reported as waiting, not as a failure`() {
        val body = installReleaseBody()

        assertTrue(
            "the release-gate refusal must return AWAITING_PARENT",
            body.contains("return UpdateAttempt.AWAITING_PARENT"),
        )
        assertEquals(
            "AWAITING_PARENT is recorded as its own outcome, not folded into HALTED or FAILED",
            1,
            Regex("UpdateAttempt\\.AWAITING_PARENT -> UpdateStatusOutcome\\.AWAITING_PARENT")
                .findAll(installer)
                .count(),
        )
    }

    @Test
    fun `the gate is decided before a byte is downloaded`() {
        val body = installReleaseBody()
        val refusal = body.indexOf("UpdateAttempt.AWAITING_PARENT")

        assertTrue("expected the refusal in installRelease", refusal > 0)
        val download = body.indexOf("downloadAndVerify")
        assertTrue("expected the download in installRelease", download > 0)
        assertTrue(
            "a version no parent has approved must not be downloaded first",
            refusal < download,
        )
    }

    @Test
    fun `a refusal leaves a receipt behind`() {
        assertTrue(
            "a silent refusal teaches nobody why the update never arrives",
            installReleaseBody().contains("DO_SILENT_UPDATE_AWAITING_PARENT"),
        )
    }

    @Test
    fun `every surface that renders an attempt knows the waiting case`() {
        listOf(
            "update/SelfUpdateWorker.kt",
            "update/SilentUpdaterWorker.kt",
            "update/SelfUpdateUi.kt",
        ).forEach { path ->
            assertTrue(
                "$path must handle a candidate that is waiting for a parent",
                File(MAIN + path).readText().contains("AWAITING_PARENT"),
            )
        }
    }

    @Test
    fun `the status screen says what a waiting update means`() {
        val screen = File(MAIN + "screens/DeviceOwnerStatusScreen.kt").readText()

        assertTrue(
            "the status line must describe the wait rather than reuse 'halted'",
            screen.contains("UpdateStatusOutcome.AWAITING_PARENT ->") &&
                screen.contains("parent"),
        )
        assertFalse(
            "a waiting update must not be described as never checked",
            screen.contains("AWAITING_PARENT -> \"never checked\""),
        )
    }

    /** The body of `installRelease`, brace-matched so a sibling function cannot satisfy an assertion. */
    private fun installReleaseBody(): String {
        val start = installer.indexOf("private fun installRelease(")
        check(start >= 0) { "installRelease was not found in SelfUpdateInstaller.kt" }
        val open = installer.indexOf('{', installer.indexOf(')', start))
        check(open > start) { "installRelease has no body" }
        var depth = 0
        for (index in open until installer.length) {
            when (installer[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return installer.substring(open, index + 1)
                }
            }
        }
        error("installRelease is not closed")
    }

    private companion object {
        const val MAIN = "src/main/java/com/jeffers/phonediary/"
    }
}
