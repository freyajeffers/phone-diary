package com.jeffers.phonediary.update

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The audit trail is part of the gate contract, not a log statement: every evaluated gate and
 * the overall verdict land in an append-only JSONL file the installer writes before and after a
 * commit attempt. This pins the record's shape so a refusal can be reconstructed after the fact.
 */
@RunWith(RobolectricTestRunner::class)
class PackageReleaseAuditTest {
    private val file = "package_release_gates.jsonl"

    @Test
    fun `every gate and the outcome are appended as json lines`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.filesDir, this.file)
        file.delete()

        val audit =
            PackageReleaseAudit.auditor(
                context = context,
                packageName = "com.jeffers.phonediary",
                versionCode = 7,
                sha256 = "a".repeat(64),
                stagedSha256 = "b".repeat(64),
            )
        audit(PackageReleaseGates.GateResult(PackageReleaseGates.Gate.ENTRY_JAR, passed = true))
        audit(
            PackageReleaseGates.GateResult(
                gate = PackageReleaseGates.Gate.REKOR_SET,
                passed = false,
                reason = "rekor_set_missing",
            ),
        )
        PackageReleaseAudit.recordOutcome(
            context = context,
            packageName = "com.jeffers.phonediary",
            versionCode = 7,
            sha256 = "a".repeat(64),
            stagedSha256 = "b".repeat(64),
            evaluation =
                PackageReleaseGates.Evaluation(
                    listOf(
                        PackageReleaseGates.GateResult(PackageReleaseGates.Gate.ENTRY_JAR, passed = true),
                        PackageReleaseGates.GateResult(
                            PackageReleaseGates.Gate.REKOR_SET,
                            passed = false,
                            reason = "rekor_set_missing",
                        ),
                    ),
                ),
        )

        val lines = file.readLines()
        assertEquals(3, lines.size)
        val gate = JSONObject(lines[0])
        assertEquals("gate", gate.getString("event"))
        assertEquals("ENTRY_JAR", gate.getString("gate"))
        assertEquals("true", gate.getString("passed"))
        assertEquals("7", gate.getString("versionCode"))
        assertEquals("a".repeat(64), gate.getString("sha256"))
        assertEquals("b".repeat(64), gate.getString("stagedSha256"))
        assertTrue("a passing gate has no reason", gate.isNull("reason"))

        val refusal = JSONObject(lines[1])
        assertEquals("REKOR_SET", refusal.getString("gate"))
        assertEquals("false", refusal.getString("passed"))
        assertEquals("rekor_set_missing", refusal.getString("reason"))

        val outcome = JSONObject(lines[2])
        assertEquals("result", outcome.getString("event"))
        assertFalse(outcome.getBoolean("allowed"))
        assertEquals("REKOR_SET", outcome.getString("failureGate"))
        assertEquals("rekor_set_missing", outcome.getString("failureReason"))
    }
}
