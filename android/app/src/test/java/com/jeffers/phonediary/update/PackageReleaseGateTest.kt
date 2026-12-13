package com.jeffers.phonediary.update

import com.jeffers.phonediary.data.ManagedDevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The parent's release gate (R9-UP-03), as the matrix the audit asked for.
 *
 * The point of every refusal here is the same: the repository's signature answers "the maintainer
 * published this", never "this family agreed to it".
 */
class PackageReleaseGateTest {
    private val goodSha = "ab".repeat(32)
    private val trojanSha = "ef".repeat(32)
    private val otherSha = "00".repeat(32)
    private val now = 1_796_745_600_000L

    private fun gate(
        packageName: String = "com.jeffers.phonediary",
        versionCode: Int = 2026120801,
        sha256: String = goodSha,
        expiresAt: String? = "2026-12-15T16:00:00Z",
    ) = ManagedDevicePolicy.ReleaseGate(packageName, versionCode, setOf(sha256), expiresAt)

    private fun candidate(
        versionCode: Int = 2026120801,
        sha256: String = goodSha,
        installedVersionCode: Long = 2026120701,
        installed: Boolean = true,
        curated: Boolean = false,
        packageName: String = "com.jeffers.phonediary",
    ) = PackageReleaseGate.Candidate(packageName, versionCode, sha256, installedVersionCode, installed, curated)

    @Test
    fun `an anchored gate that matches the candidate allows it`() {
        assertEquals(
            PackageReleaseGate.Verdict.Allowed,
            PackageReleaseGate.decide(gate(), candidate(), now),
        )
    }

    @Test
    fun `an apk whose hash differs from the parent pin is refused`() {
        assertEquals(
            PackageReleaseGate.Verdict.Refused(PackageReleaseGate.REASON_APK_SHA256_MISMATCH),
            PackageReleaseGate.decide(gate(), candidate(sha256 = trojanSha), now),
        )
    }

    @Test
    fun `a curated package with no gate is refused`() {
        assertEquals(
            PackageReleaseGate.Verdict.Refused(PackageReleaseGate.REASON_GATE_MISSING),
            PackageReleaseGate.decide(
                gate = null,
                candidate = candidate(curated = true, packageName = "com.jeffers.pantrycraft"),
                nowEpochMillis = now,
            ),
        )
    }

    @Test
    fun `the app itself still updates without a gate on a single-custody family`() {
        assertEquals(
            PackageReleaseGate.Verdict.Allowed,
            PackageReleaseGate.decide(gate = null, candidate = candidate(), nowEpochMillis = now),
        )
    }

    @Test
    fun `a gate naming another version code is refused`() {
        assertEquals(
            PackageReleaseGate.Verdict.Refused(PackageReleaseGate.REASON_GATE_MISMATCH),
            PackageReleaseGate.decide(gate(versionCode = 2026120801), candidate(versionCode = 2026120901), now),
        )
    }

    @Test
    fun `anti-rollback beats a gate that names an older version`() {
        assertEquals(
            PackageReleaseGate.Verdict.Refused(PackageReleaseGate.REASON_VERSION_NOT_NEWER),
            PackageReleaseGate.decide(
                gate(versionCode = 2026120701),
                candidate(versionCode = 2026120701, installedVersionCode = 2026120801),
                now,
            ),
        )
    }

    @Test
    fun `an expired gate is refused`() {
        assertEquals(
            PackageReleaseGate.Verdict.Refused(PackageReleaseGate.REASON_GATE_EXPIRED),
            PackageReleaseGate.decide(gate(expiresAt = "2026-12-08T15:59:59Z"), candidate(), now),
        )
    }

    @Test
    fun `a gate whose expiry cannot be read is treated as expired`() {
        assertEquals(
            PackageReleaseGate.Verdict.Refused(PackageReleaseGate.REASON_GATE_EXPIRED),
            PackageReleaseGate.decide(gate(expiresAt = "next tuesday"), candidate(), now),
        )
    }

    @Test
    fun `a gate without an expiry does not expire`() {
        assertEquals(
            PackageReleaseGate.Verdict.Allowed,
            PackageReleaseGate.decide(gate(expiresAt = null), candidate(), now),
        )
    }

    @Test
    fun `a curated package that is not installed is a decision, not an update`() {
        assertEquals(
            PackageReleaseGate.Verdict.Refused(PackageReleaseGate.REASON_NOT_INSTALLED),
            PackageReleaseGate.decide(
                gate = gate(packageName = "com.jeffers.pantrycraft"),
                candidate =
                    candidate(
                        installed = false,
                        installedVersionCode = 0,
                        curated = true,
                        packageName = "com.jeffers.pantrycraft",
                    ),
                nowEpochMillis = now,
            ),
        )
    }

    @Test
    fun `a gate for a different package is refused`() {
        assertEquals(
            PackageReleaseGate.Verdict.Refused(PackageReleaseGate.REASON_GATE_MISMATCH),
            PackageReleaseGate.decide(
                gate = gate(packageName = "com.jeffers.pantrycraft"),
                candidate = candidate(packageName = "com.jeffers.phonediary"),
                nowEpochMillis = now,
            ),
        )
    }

    @Test
    fun `policy parsing accepts an array of gates and ignores malformed ones`() {
        val policy =
            ManagedDevicePolicy.fromBody(
                """
                {
                  "device_owner": {
                    "auto_update": {
                      "enabled": true,
                      "package_release_gates": [
                        {"package": "com.jeffers.pantrycraft", "version_code": 2026120802,
                         "apk_sha256": "$otherSha", "expires_at": "2026-12-20T00:00:00Z"},
                        {"package": "com.jeffers.phonediary", "version_code": 2026120801,
                         "apk_sha256": "$goodSha"},
                        {"package": "not a package", "version_code": 5, "apk_sha256": "$goodSha"},
                        {"package": "com.jeffers.phonediary", "version_code": 0, "apk_sha256": "$goodSha"},
                        {"package": "com.jeffers.phonediary", "version_code": 7, "apk_sha256": "short"}
                      ]
                    }
                  }
                }
                """.trimIndent(),
            )

        assertEquals(2, policy.packageReleaseGates.size)
        assertEquals(
            setOf(otherSha),
            policy.packageReleaseGates["com.jeffers.pantrycraft"]?.apkSha256s,
        )
        assertEquals(2026120801, policy.packageReleaseGates["com.jeffers.phonediary"]?.versionCode)
    }

    @Test
    fun `a gate may approve several hashes for one version`() {
        val policy =
            ManagedDevicePolicy.fromBody(
                """
                {
                  "device_owner": {
                    "auto_update": {
                      "package_release_gates": {
                        "com.jeffers.pantrycraft": {
                          "version_code": 2026120802,
                          "apk_sha256": "$otherSha",
                          "allowed_apk_sha256": ["$goodSha", "$trojanSha", "not-a-hash"]
                        }
                      }
                    }
                  }
                }
                """.trimIndent(),
            )

        val gate = policy.packageReleaseGates["com.jeffers.pantrycraft"]
        // The unreadable entry is dropped; the three that are SHA-256 shaped are kept, including
        // the one named by the single-hash key.
        assertEquals(setOf(goodSha, trojanSha, otherSha), gate?.apkSha256s)
        assertEquals(
            PackageReleaseGate.Verdict.Allowed,
            PackageReleaseGate.decide(
                gate = gate,
                candidate =
                    candidate(
                        packageName = "com.jeffers.pantrycraft",
                        versionCode = 2026120802,
                        sha256 = trojanSha,
                        curated = true,
                        installedVersionCode = 2026120801,
                    ),
                nowEpochMillis = now,
            ),
        )
    }

    @Test
    fun `policy parsing accepts the object form keyed by package`() {
        val policy =
            ManagedDevicePolicy.fromBody(
                """
                {
                  "device_owner": {
                    "auto_update": {
                      "package_release_gates": {
                        "com.jeffers.pantrycraft": {"version_code": 2026120802, "apk_sha256": "$otherSha"}
                      }
                    }
                  }
                }
                """.trimIndent(),
            )

        assertTrue(policy.packageReleaseGates.containsKey("com.jeffers.pantrycraft"))
        assertEquals(2026120802, policy.packageReleaseGates["com.jeffers.pantrycraft"]?.versionCode)
    }

    @Test
    fun `an empty curated list authorises nobody`() {
        val policy = ManagedDevicePolicy(autoUpdate = true, curatedUpdatePackages = emptySet())

        assertTrue(SelfUpdatePolicy.allowsPackage(policy, "com.jeffers.phonediary"))
        assertEquals(false, SelfUpdatePolicy.allowsPackage(policy, "com.jeffers.pantrycraft"))
    }
}
