package com.jeffers.phonediary.admin

import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R12-A1-01: `setUserControlDisabledPackages()` was guarded on API 34 in six files.
 *
 * The method has been public since API 30, so on an Android 13 phone every one of those
 * guards skipped the call that takes Force Stop and Clear Storage away from Settings — and
 * Clear Storage is a full local reset of the paired identity, the policy cache and the
 * usage ledger. The bound is therefore the platform's, not the one this project happened to
 * test on, and the check that it stays that way is a scan of the module rather than a
 * device run: the same wrong constant in six files is exactly the mistake a per-file test
 * would have let through again.
 */
class UserControlSupportTest {
    @Test
    fun `the boundary is API 30, the level the method was published at`() {
        assertEquals(30, UserControlSupport.MIN_API)
        assertEquals(30, android.os.Build.VERSION_CODES.R)
    }

    @Test
    fun `an Android 13 phone takes the call`() {
        // The three levels that matter to this project: the API this P0 was found on, the
        // floor one below the platform minimum that has the method, and this build's minSdk.
        assertFalse(UserControlSupport.available(29))
        assertTrue(UserControlSupport.available(30))
        assertTrue(UserControlSupport.available(33))
        assertTrue(UserControlSupport.available(34))
    }

    @Test
    fun `the guarded operation runs at API 30 and is a no-op below it`() {
        var calls = 0

        assertTrue(UserControlSupport.ifAvailable(30) { calls++ })
        assertFalse(UserControlSupport.ifAvailable(29) { calls++ })

        assertEquals("the DPM operation must run only at API 30 and newer", 1, calls)
    }

    @Test
    fun `no site guards the call on the newer constant any more`() {
        val offenders =
            featureAdminSources()
                // Comments are stripped first: the wrapper's own KDoc names the constant it
                // replaced, and a guard that also read documentation would fail on the
                // description of the rule it enforces.
                .filter { file -> codeOnly(file.readText()).contains("UPSIDE_DOWN_CAKE") }
                .map { file -> file.relativeTo(featureAdminDir()).path }
        assertEquals(
            "these files still gate user control on API 34",
            emptyList<String>(),
            offenders,
        )
    }

    @Test
    fun `every read and write of the user-control list goes through the one answer`() {
        val callSites =
            featureAdminSources().filter { source ->
                codeOnly(source.readText()).contains("UserControlDisabledPackages(")
            }
        assertTrue("the call sites still exist: the guard must be meaningful", callSites.size >= 5)
        for (file in callSites) {
            assertTrue(
                "${file.relativeTo(featureAdminDir()).path} calls the platform without asking UserControlSupport",
                codeOnly(file.readText()).contains("UserControlSupport.available("),
            )
        }
    }

    private fun featureAdminDir(): File = File("../feature-admin/src/main/java")

    private fun featureAdminSources(): List<File> {
        val files = allMainSources().filter { file -> file.path.contains("/feature-admin/") }
        return files
    }
}
