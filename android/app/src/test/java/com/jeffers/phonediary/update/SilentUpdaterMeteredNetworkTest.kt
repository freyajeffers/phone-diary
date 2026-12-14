package com.jeffers.phonediary.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * W14-01 §2: zero background APK downloads on metered networks.
 *
 * The daily updater is the only thing in this product that transfers a multi-megabyte APK
 * without a person asking for it, and a prepaid family plan is exactly who the bandwidth
 * SLA protects. Both WorkManager registrations in `SilentUpdaterWorker` — the daily
 * periodic check and the parent-triggered `check_update` — must therefore require an
 * UNMETERED network. WorkManager enforces the constraint at enqueue time, so a change to
 * CONNECTED here is a policy regression, not a preference: it is a silent cellular
 * download for the one update path that never asks.
 *
 * The contract is asserted against the source because WorkManager's request builder needs
 * a Context; the rest of the update logic is covered by behaviour tests
 * (`SelfUpdateGateNoticeTest`, `PackageReleaseGateTest`, `UpdateAttemptLedgerTest`).
 */
class SilentUpdaterMeteredNetworkTest {
    private val worker = File(MAIN + "update/SilentUpdaterWorker.kt").readText()

    @Test
    fun `the daily background update requires an unmetered network`() {
        val body = enqueueBody("enqueuePeriodic")
        assertTrue(
            "the periodic update must set NetworkType.UNMETERED",
            body.contains(".setRequiredNetworkType(NetworkType.UNMETERED)"),
        )
        assertFalse(
            "the periodic update must not run on a metered network (CONNECTED)",
            body.contains("NetworkType.CONNECTED"),
        )
    }

    @Test
    fun `the parent-triggered update check also waits for an unmetered network`() {
        val body = enqueueBody("enqueueNow")
        assertTrue(
            "the immediate update must set NetworkType.UNMETERED",
            body.contains(".setRequiredNetworkType(NetworkType.UNMETERED)"),
        )
        assertFalse(
            "check_update must not download an APK on a metered network",
            body.contains("NetworkType.CONNECTED"),
        )
    }

    @Test
    fun `no update registration in this worker asks for any other network type`() {
        val pattern = Regex("setRequiredNetworkType\\(NetworkType\\.([A-Z_]+)\\)")
        val registrations = pattern.findAll(worker).map { it.groupValues[1] }.toList()
        assertTrue("expected both update paths to register a constraint", registrations.size >= 2)
        assertTrue(
            "every updater registration must be UNMETERED, got $registrations",
            registrations.all { it == "UNMETERED" },
        )
    }

    /** The body of one companion-object registration, brace-matched so a sibling cannot satisfy it. */
    private fun enqueueBody(name: String): String {
        val start = worker.indexOf("fun $name(")
        check(start >= 0) { "$name was not found in SilentUpdaterWorker.kt" }
        val open = worker.indexOf('{', worker.indexOf(')', start))
        check(open > start) { "$name has no body" }
        var depth = 0
        for (index in open until worker.length) {
            when (worker[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return worker.substring(open, index + 1)
                }
            }
        }
        error("$name is not closed")
    }

    private companion object {
        const val MAIN = "src/main/java/com/jeffers/phonediary/"
    }
}
