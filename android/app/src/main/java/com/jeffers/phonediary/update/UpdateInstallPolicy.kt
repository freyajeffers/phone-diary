package com.jeffers.phonediary.update

import android.content.Context
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore

/**
 * Single policy boundary shared by every PackageInstaller submission path.
 *
 * Both halves matter, and they answer different questions:
 *
 * - [managedPolicyAllows] asks whether the *policy* wants this package updated at all;
 * - [releaseGateVerdict] asks whether the parent approved *these bytes* (R9-UP-03).
 *
 * The second check is what a Device Owner install actually needs, because "the repository signed
 * it" is a statement about the maintainer's key rather than about this family's consent. It lives
 * behind the same entry point so a second install path cannot skip it.
 */
internal object UpdateInstallPolicy {
    fun managedPolicyAllows(
        policy: ManagedDevicePolicy,
        packageName: String,
    ): Boolean =
        policy.autoUpdate &&
            SelfUpdatePolicy.repositoryBaseUrl(policy) != null &&
            SelfUpdatePolicy.allowsPackage(policy, packageName)

    /** The pure decision's input, so a test can drive it without a Context or a policy file. */
    fun candidateOf(
        release: FdroidRelease,
        installedVersionCode: Long,
        packageName: String = BuildConfig.APPLICATION_ID,
    ): PackageReleaseGate.Candidate =
        PackageReleaseGate.Candidate(
            packageName = packageName,
            versionCode = release.versionCode,
            sha256 = release.sha256,
            installedVersionCode = installedVersionCode,
            installed = installedVersionCode > 0L,
            curated = packageName != BuildConfig.APPLICATION_ID,
        )

    /**
     * The whole policy decision for one candidate, as a value.
     *
     * The installer needs this shape — rather than an exception — because a candidate waiting for
     * a parent's pin must not burn the two-strike retry budget that exists for *broken* updates:
     * a refusal by policy is "not yet", and a refusal by failure is "stop trying".
     */
    sealed interface Decision {
        data object Allowed : Decision

        data class Refused(
            val reason: String,
        ) : Decision
    }

    fun decision(
        policy: ManagedDevicePolicy,
        packageName: String,
        release: FdroidRelease,
        installedVersionCode: Long,
    ): Decision {
        if (!managedPolicyAllows(policy, packageName)) return Decision.Refused("policy_disallows_package")
        return when (
            val verdict =
                PackageReleaseGate.decide(
                    gate = SelfUpdatePolicy.gateFor(policy, packageName),
                    candidate = candidateOf(release, installedVersionCode, packageName),
                    nowEpochMillis = System.currentTimeMillis(),
                )
        ) {
            PackageReleaseGate.Verdict.Allowed -> Decision.Allowed
            is PackageReleaseGate.Verdict.Refused -> Decision.Refused(verdict.reason)
        }
    }

    fun requireAllowed(
        context: Context,
        packageName: String,
        release: FdroidRelease,
        installedVersionCode: Long,
    ) {
        if (!DeviceOwnerGuard.isOwner(context)) return
        val decision = decision(currentPolicy(context), packageName, release, installedVersionCode)
        if (decision is Decision.Refused) {
            throw SecurityException("managed package update is not parent-approved: ${decision.reason}")
        }
    }

    fun currentPolicy(context: Context): ManagedDevicePolicy =
        PolicyStore(context)
            .load()
            ?.let { ManagedDevicePolicy.fromBody(it.body) }
            ?: ManagedDevicePolicy()
}
