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

    fun allowsPackage(
        policy: ManagedDevicePolicy,
        packageName: String,
    ): Boolean =
        packageName == com.jeffers.phonediary.BuildConfig.APPLICATION_ID ||
            policy.curatedUpdatePackages.isEmpty() ||
            packageName in policy.curatedUpdatePackages

    fun packages(policy: ManagedDevicePolicy): Set<String> =
        linkedSetOf(com.jeffers.phonediary.BuildConfig.APPLICATION_ID).apply {
            addAll(
                policy.curatedUpdatePackages
                    .filter { FdroidIndexVerifier.trustedSigner(it) != null },
            )
        }
}
