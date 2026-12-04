package com.jeffers.phonediary.update

import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore

/** Single policy boundary shared by every PackageInstaller submission path. */
internal object UpdateInstallPolicy {
    fun managedPolicyAllows(
        policy: ManagedDevicePolicy,
        packageName: String,
    ): Boolean =
        policy.autoUpdate &&
            SelfUpdatePolicy.repositoryBaseUrl(policy) != null &&
            SelfUpdatePolicy.allowsPackage(policy, packageName)

    fun requireAllowed(
        context: Context,
        packageName: String,
    ) {
        if (!DeviceOwnerGuard.isOwner(context)) return
        val policy =
            PolicyStore(context)
                .load()
                ?.let { ManagedDevicePolicy.fromBody(it.body) }
                ?: ManagedDevicePolicy()
        check(managedPolicyAllows(policy, packageName)) {
            "managed package update is not allowed by policy"
        }
    }
}
