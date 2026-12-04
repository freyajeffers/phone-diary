package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build

/** Clears managed package and user-restriction state before Device Owner removal. */
object DeviceOwnerStateCleaner {
    fun clearAllRestrictions(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        val current =
            runCatching { manager.getUserRestrictions(admin).keySet() }
                .getOrElse { return listOf("read_restrictions") }
        val errors = mutableListOf<String>()
        current.forEach { restriction ->
            runCatching { manager.clearUserRestriction(admin, restriction) }
                .onFailure { errors += "clear_restriction:$restriction" }
        }
        return errors
    }

    fun clearAllPackageControls(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        val installed =
            runCatching {
                context.packageManager
                    .getInstalledApplications(
                        android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES or
                            android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS,
                    ).map { it.packageName }
                    .toSet()
            }.getOrElse { return listOf("read_package_inventory") }
        val baseline =
            DeviceOwnerStateLedger
                .read(context)
                .packageBaselines
                .map { it.packageName }
                .toSet()
        val targets =
            DeviceOwnerStateLedger.packageControlTargets(installed, baseline, context.packageName)
        val errors = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                manager.setUserControlDisabledPackages(admin, emptyList())
                check(manager.getUserControlDisabledPackages(admin).isEmpty())
            }.onFailure { errors += "clear_user_control" }
        }
        targets.forEach { packageName ->
            val hidden =
                runCatching { manager.isApplicationHidden(admin, packageName) }
                    .onFailure { errors += "read_hidden:$packageName" }
                    .getOrDefault(false)
            if (hidden) {
                runCatching {
                    manager.setApplicationHidden(admin, packageName, false)
                    check(!manager.isApplicationHidden(admin, packageName))
                }.onFailure { errors += "unhide:$packageName" }
            }
            val uninstallBlocked =
                runCatching { manager.isUninstallBlocked(admin, packageName) }
                    .onFailure { errors += "read_uninstall_block:$packageName" }
                    .getOrDefault(false)
            if (uninstallBlocked) {
                runCatching {
                    manager.setUninstallBlocked(admin, packageName, false)
                    check(!manager.isUninstallBlocked(admin, packageName))
                }.onFailure { errors += "unblock_uninstall:$packageName" }
            }
            val suspended =
                runCatching { context.packageManager.isPackageSuspended(packageName) }
                    .onFailure { errors += "read_suspension:$packageName" }
                    .getOrDefault(false)
            if (suspended) {
                runCatching {
                    manager.setPackagesSuspended(admin, arrayOf(packageName), false)
                    check(!context.packageManager.isPackageSuspended(packageName))
                }.onFailure { errors += "unsuspend:$packageName" }
            }
        }
        return errors
    }
}
