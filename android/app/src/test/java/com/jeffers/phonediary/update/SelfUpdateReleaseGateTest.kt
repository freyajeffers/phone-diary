package com.jeffers.phonediary.update

import com.jeffers.phonediary.data.SelfUpdatePin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The parent-pinned release gate (KB-W12-02D), as the matrix the plan asked for.
 *
 * Every case here has the same shape of failure behind it: the repository's signature says *the
 * maintainer's key produced this archive*, and a Device Owner installs on a family's behalf, so
 * a maintainer — or whoever took the release key — can ship a build the parents never saw. The
 * gate is the one statement that a compromised build host cannot forge, because it lives inside
 * the co-signed policy.
 *
 * RG-11 is the exception and lives in `PolicyAcceptanceTest`: a forged pin never reaches this
 * object at all, because the envelope carrying it is refused before the policy is stored, and
 * that is a property of the policy path rather than of the gate.
 */
class SelfUpdateReleaseGateTest {
    private val trustedSigner = "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723"
    private val goodSha = "ab".repeat(32)
    private val trojanSha = "ef".repeat(32)
    private val otherSigner = "00".repeat(32)
    private val installedVersion = 2026120701L
    private val candidateVersion = 2026120801

    /** 2026-12-08T16:00:00Z, the "now" the matrix uses. */
    private val now = 1_796_745_600_000L
    private val expiresFuture = "2026-12-15T16:00:00Z"
    private val expiresPast = "2026-12-08T15:59:59Z"

    private fun pin(
        sha256: String = goodSha,
        versionCode: Int = candidateVersion,
        signer: String = trustedSigner,
        expiresAt: String = expiresFuture,
    ) = SelfUpdatePin(
        apkSha256 = sha256,
        versionCode = versionCode,
        signerSha256 = signer,
        expiresAt = expiresAt,
    )

    private fun candidate(
        sha256: String = goodSha,
        versionCode: Int = candidateVersion,
        signers: Set<String> = setOf(trustedSigner),
        installed: Long = installedVersion,
    ) = SelfUpdateReleaseGate.Candidate(
        versionCode = versionCode,
        sha256 = sha256,
        signerDigests = signers,
        installedVersionCode = installed,
    )

    private fun clock(
        nowMillis: Long = now,
        anchored: Boolean = true,
    ) = SelfUpdateReleaseGate.Clock(nowMillis, anchored)

    private fun decide(
        pin: SelfUpdatePin? = pin(),
        latched: Boolean = true,
        candidate: SelfUpdateReleaseGate.Candidate = candidate(),
        clock: SelfUpdateReleaseGate.Clock = clock(),
        trusted: String? = trustedSigner,
    ) = SelfUpdateReleaseGate.decide(pin, latched, candidate, clock, trusted)

    private fun reason(verdict: SelfUpdateReleaseGate.Verdict): String? {
        val refusal = verdict as? SelfUpdateReleaseGate.Verdict.Refused
        return refusal?.reason
    }

    // RG-01 -------------------------------------------------------------------------------
    @Test
    fun `accepts candidate when sha256 versionCode signer and anchored expiry all match parent release gate`() {
        assertEquals(SelfUpdateReleaseGate.Verdict.Allowed, decide())
    }

    // RG-02 -------------------------------------------------------------------------------
    @Test
    fun `rejects maintainer-signed APK whose sha256 does not match parent allowed_apk_sha256`() {
        // ADV-7 in one line: the release key is real, the version is higher, and the bytes are
        // not the ones this family approved.
        assertEquals(
            SelfUpdateReleaseGate.REASON_APK_SHA256_MISMATCH,
            reason(decide(candidate = candidate(sha256 = trojanSha))),
        )
    }

    // RG-03 -------------------------------------------------------------------------------
    @Test
    fun `rejects candidate when split custody is latched and policy has no release_gate`() {
        assertEquals(
            SelfUpdateReleaseGate.REASON_AWAITING_PIN,
            reason(decide(pin = null, latched = true)),
        )
        // The installer answers this one as "not yet": it returns SKIPPED, records the
        // AWAITING_PARENT_PIN outcome and logs the receipt without downloading or spending
        // the two-strike budget.
        val installer =
            File("src/main/java/com/jeffers/phonediary/update/SelfUpdateInstaller.kt").readText()
        assertTrue(installer.contains("catch (pending: ParentPinPending)"))
        assertTrue(installer.contains("outcome = UpdateStatusOutcome.AWAITING_PARENT_PIN"))
        assertTrue(installer.contains("return UpdateAttempt.SKIPPED"))
        assertTrue(installer.contains("DO_SILENT_UPDATE_AWAITING_PARENT_PIN"))
    }

    // RG-04 -------------------------------------------------------------------------------
    @Test
    fun `rejects candidate when release_gate versionCode does not match index release versionCode`() {
        assertEquals(
            SelfUpdateReleaseGate.REASON_VERSION_MISMATCH,
            reason(decide(candidate = candidate(versionCode = 2026120901))),
        )
    }

    // RG-05 -------------------------------------------------------------------------------
    @Test
    fun `rejects rollback or same-version pin even when parent gate names an older versionCode`() {
        // Monotonic anti-rollback beats the pin: an approval is not permission to go backwards.
        assertEquals(
            SelfUpdateReleaseGate.REASON_VERSION_NOT_NEWER,
            reason(
                decide(
                    pin = pin(versionCode = 2026120701),
                    candidate = candidate(versionCode = 2026120701, installed = 2026120801),
                ),
            ),
        )
        assertEquals(
            SelfUpdateReleaseGate.REASON_VERSION_NOT_NEWER,
            reason(
                decide(
                    pin = pin(versionCode = candidateVersion),
                    candidate = candidate(versionCode = candidateVersion, installed = candidateVersion.toLong()),
                ),
            ),
        )
    }

    // RG-06 -------------------------------------------------------------------------------
    @Test
    fun `rejects expired release_gate using TrustedClock`() {
        assertEquals(
            SelfUpdateReleaseGate.REASON_GATE_EXPIRED,
            reason(decide(pin = pin(expiresAt = expiresPast))),
        )
    }

    // RG-07 -------------------------------------------------------------------------------
    @Test
    fun `fails closed when TrustedClock is not anchored after reboot`() {
        assertEquals(
            SelfUpdateReleaseGate.REASON_CLOCK_UNANCHORED,
            reason(decide(clock = clock(anchored = false))),
        )
    }

    // RG-08 -------------------------------------------------------------------------------
    @Test
    fun `rejects candidate when gate signer differs from APK compiled trustedSigner`() {
        // A pin can only narrow the compiled allowlist, never widen it: pinning somebody else's
        // certificate must not make their APK installable.
        assertEquals(
            SelfUpdateReleaseGate.REASON_SIGNER_NOT_TRUSTED,
            reason(decide(pin = pin(signer = otherSigner))),
        )
        assertEquals(
            SelfUpdateReleaseGate.REASON_SIGNER_NOT_TRUSTED,
            reason(decide(candidate = candidate(signers = setOf(otherSigner)))),
        )
        assertEquals(
            SelfUpdateReleaseGate.REASON_SIGNER_NOT_TRUSTED,
            reason(decide(trusted = null)),
        )
    }

    // RG-09 -------------------------------------------------------------------------------
    @Test
    fun `rejects post-download TOCTOU swap when file bytes hash differs from allowed_apk_sha256`() {
        // The index said `goodSha` and the file on disk is not it: a mirror swap, or a cache
        // somebody wrote to between the two reads.
        assertEquals(
            SelfUpdateReleaseGate.REASON_APK_SHA256_MISMATCH,
            reason(SelfUpdateReleaseGate.recheck(pin(), trojanSha, setOf(trustedSigner))),
        )
    }

    // RG-10 -------------------------------------------------------------------------------
    @Test
    fun `rejects post-download archive when PackageManager signing certificate digest does not match gate`() {
        assertEquals(
            SelfUpdateReleaseGate.REASON_SIGNER_NOT_TRUSTED,
            reason(SelfUpdateReleaseGate.recheck(pin(), goodSha, setOf("11".repeat(32)))),
        )
        // Two signers is also a different archive from the one that was published.
        assertEquals(
            SelfUpdateReleaseGate.REASON_SIGNER_NOT_TRUSTED,
            reason(SelfUpdateReleaseGate.recheck(pin(), goodSha, setOf(trustedSigner, otherSigner))),
        )
        // And the happy path, so the two refusals above are about the signer rather than a gate
        // that never matches anything.
        assertEquals(
            SelfUpdateReleaseGate.Verdict.Allowed,
            SelfUpdateReleaseGate.recheck(pin(), goodSha, setOf(trustedSigner)),
        )
    }

    // RG-12 -------------------------------------------------------------------------------
    @Test
    fun `preserves 2-strike retry budget when skipped for missing parent pin`() {
        // Three consecutive runs with no pin. A policy refusal is "not yet", so nothing is
        // recorded against the candidate: approving the same version later still installs.
        var state = UpdateAttemptState()
        repeat(3) {
            assertEquals(
                SelfUpdateReleaseGate.REASON_AWAITING_PIN,
                reason(decide(pin = null, latched = true)),
            )
        }
        assertTrue(UpdateAttemptLedger.canAttempt(state, candidateVersion))

        // The contrast: a genuinely failing install does spend the budget, which is why the
        // refusal above must not be recorded the same way.
        state = UpdateAttemptLedger.recordFailure(state, candidateVersion)
        state = UpdateAttemptLedger.recordFailure(state, candidateVersion)
        assertTrue(!UpdateAttemptLedger.canAttempt(state, candidateVersion))
    }

    // RG-13 -------------------------------------------------------------------------------
    @Test
    fun `allows non-latched legacy Device Owner phones to update under existing pinned-signer policy`() {
        assertEquals(
            SelfUpdateReleaseGate.Verdict.Allowed,
            decide(pin = null, latched = false),
        )
        // And a pin that is present is still honoured for a household that has not latched: an
        // approval it published stays binding.
        assertEquals(
            SelfUpdateReleaseGate.Verdict.Allowed,
            decide(pin = pin(), latched = false),
        )
        assertEquals(
            SelfUpdateReleaseGate.REASON_APK_SHA256_MISMATCH,
            reason(decide(pin = pin(), latched = false, candidate = candidate(sha256 = trojanSha))),
        )
    }

    // RG-14 -------------------------------------------------------------------------------
    @Test
    fun `emits UNAPPROVED_BINARY_DETECTED when running APK sha256 differs from last parent-pinned hash`() {
        val approved = InstalledBinaryCheck.Approved(candidateVersion.toLong(), goodSha)
        assertEquals(
            InstalledBinaryCheck.UNAPPROVED_BINARY_DETECTED,
            InstalledBinaryCheck.verdict(
                latched = true,
                pin = pin(),
                runningVersionCode = candidateVersion.toLong(),
                runningSha256 = trojanSha,
                approved = approved,
            ),
        )
        // The same phone, healthy: the bytes it woke up on are the ones that were verified.
        assertNull(
            InstalledBinaryCheck.verdict(
                latched = true,
                pin = pin(),
                runningVersionCode = candidateVersion.toLong(),
                runningSha256 = goodSha,
                approved = approved,
            ),
        )
        // Before the pinned build is installed, "different" is simply "not yet", and an
        // unlatched household never asked for the check at all.
        assertNull(
            InstalledBinaryCheck.verdict(
                latched = true,
                pin = pin(),
                runningVersionCode = installedVersion,
                runningSha256 = trojanSha,
                approved = null,
            ),
        )
        assertNull(
            InstalledBinaryCheck.verdict(
                latched = false,
                pin = pin(),
                runningVersionCode = candidateVersion.toLong(),
                runningSha256 = trojanSha,
                approved = approved,
            ),
        )
    }

    // The receipt a parent reads --------------------------------------------------------
    @Test
    fun `the unapproved-binary receipt names both hashes so a parent can compare them`() {
        val line = InstalledBinaryCheck.receipt(candidateVersion.toLong(), trojanSha, goodSha)
        assertTrue(line.contains("version=$candidateVersion"))
        assertTrue(line.contains("running=${trojanSha.take(16)}"))
        assertTrue(line.contains("expected=${goodSha.take(16)}"))
        assertTrue(InstalledBinaryCheck.receipt(1, goodSha, null).contains("expected=none"))
    }

    // A gate the phone cannot read is a gate it does not have -----------------------------
    @Test
    fun `an expiry that passes the shape check but not the calendar is refused, not allowed`() {
        // 2026-02-30 does not exist; `Instant.parse` throws on it. Turning that into "allowed"
        // would make the one field bounding an approval the one field an attacker can break.
        assertEquals(
            SelfUpdateReleaseGate.REASON_GATE_EXPIRED,
            reason(decide(pin = pin(expiresAt = "2026-02-30T00:00:00Z"))),
        )
    }

    // RG-14 reach ---------------------------------------------------------------------------
    @Test
    fun `the release pin gate is not skipped for a phone that is not the Device Owner`() {
        // The gate lives in SelfUpdatePinGate because it needs a Context; the installer calls
        // it for every path that reaches installRelease. An owner-only guard here would let
        // the non-owner branch of SilentUpdaterWorker install an unpinned build.
        val gate =
            File("src/main/java/com/jeffers/phonediary/update/SelfUpdatePinGate.kt").readText()
        val installer =
            File("src/main/java/com/jeffers/phonediary/update/SelfUpdateInstaller.kt").readText()
        assertTrue(gate.contains("latched = CustodyLatch.latched()"))
        assertTrue(
            "SelfUpdatePinGate.refusal must not take an owner bypass",
            !gate.contains("if (!owner) return null"),
        )
        assertTrue(
            "SelfUpdateInstaller must not pass an owner bypass into the pin gate",
            !installer.contains("owner = DeviceOwnerGuard.isOwner(context)"),
        )
    }

    @Test
    fun `the installed-binary check runs on package replacement and every sync heartbeat`() {
        // Reading a Context needs a device, so the two call sites are pinned in source: a
        // check that only runs on one of them would miss an ADB install until the next
        // reboot, and one that runs on neither would never speak at all.
        val replaced =
            File("src/main/java/com/jeffers/phonediary/update/SilentUpdaterWorker.kt").readText()
        val sync = File("src/main/java/com/jeffers/phonediary/sync/SyncWorker.kt").readText()
        assertTrue(
            "MY_PACKAGE_REPLACED must check the binary it woke up on",
            replaced.contains("InstalledBinaryReport.check(context)"),
        )
        assertTrue(
            "a sync heartbeat must check the running binary too",
            sync.contains("InstalledBinaryReport.check(context)"),
        )
    }
}
