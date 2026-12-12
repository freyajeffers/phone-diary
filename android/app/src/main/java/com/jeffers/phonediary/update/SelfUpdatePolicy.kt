package com.jeffers.phonediary.update

import com.jeffers.phonediary.data.ManagedDevicePolicy

/** Safe, pure interpretation of the signed updater controls. */
internal object SelfUpdatePolicy {
    const val DEFAULT_REPOSITORY_BASE_URL = "https://fdroid.freyajeffers.rocks/repo/"

    fun repositoryBaseUrl(policy: ManagedDevicePolicy): String? {
        val configured = policy.updateRepositoryUrl ?: return DEFAULT_REPOSITORY_BASE_URL
        val normalized = configured.trim().trimEnd('/') + "/"
        return normalized.takeIf { it == DEFAULT_REPOSITORY_BASE_URL }
    }

    /**
     * Which packages the policy asks the phone to update at all.
     *
     * This used to fail open: an empty `curated_pkgs` list meant "every package", so a policy
     * that mentioned no curated package authorised the phone to update anything the index
     * carried (R9-UP-03). A list that names nobody now authorises nobody, and the phone's own
     * package stays in scope because that is the same statement as `auto_update: true`.
     */
    fun allowsPackage(
        policy: ManagedDevicePolicy,
        packageName: String,
    ): Boolean =
        packageName == com.jeffers.phonediary.BuildConfig.APPLICATION_ID ||
            packageName in policy.curatedUpdatePackages

    fun packages(policy: ManagedDevicePolicy): Set<String> =
        linkedSetOf(com.jeffers.phonediary.BuildConfig.APPLICATION_ID).apply {
            addAll(policy.curatedUpdatePackages.filter { FdroidIndexVerifier.trustedSigner(it) != null })
        }

    /** The parent's pin for one package, when the signed policy carries one. */
    fun gateFor(
        policy: ManagedDevicePolicy,
        packageName: String,
    ): ManagedDevicePolicy.ReleaseGate? = policy.packageReleaseGates[packageName]
}
