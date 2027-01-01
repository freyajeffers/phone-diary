package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager

/** Restores only baseline-enabled system applications after managed provisioning. */
object DeviceOwnerSystemAppRestorer {
    fun restoreSystemApps(context: Context): Int = restoreSystemAppsResult(context).restored

    data class Result(
        val restored: Int,
        val errors: List<String>,
    )

    fun restoreSystemAppsResult(context: Context): Result {
        if (!DeviceOwnerGuard.isOwner(context)) return Result(0, listOf("not_device_owner"))
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return Result(0, listOf("device_policy_unavailable"))
        val admin = PhoneDiaryAdmin.component(context)
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.systemAppsCaptured) return Result(0, listOf("system_app_baseline_unavailable"))
        val currentApplications =
            runCatching {
                context.packageManager
                    .getInstalledApplications(
                        PackageManager.ApplicationInfoFlags.of(
                            (PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS)
                                .toLong(),
                        ),
                    )
            }.getOrElse { return Result(0, listOf("system_app_inventory_unavailable")) }
        val currentEnabled = currentApplications.associate { info -> info.packageName to info.enabled }
        val strippedSystemApps =
            currentApplications
                .asSequence()
                .filter { info ->
                    (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        (info.flags and android.content.pm.ApplicationInfo.FLAG_INSTALLED) == 0
                }.map { it.packageName }
                .toSet()
        var restored = 0
        val excludedPackages = setOf(context.packageName)
        val errors =
            SystemAppPolicy
                .missingBaselinePackages(state.systemAppBaselines, currentEnabled, excludedPackages)
                .map { "system_app_inventory_missing:$it" }
                .toMutableList()
        val targets =
            SystemAppPolicy.restoreTargets(
                state.systemAppBaselines,
                currentEnabled,
                excludedPackages = excludedPackages,
                strippedSystemApps = strippedSystemApps,
            )
        targets.forEach { packageName ->
            runCatching {
                manager.enableSystemApp(admin, packageName)
                check(
                    context.packageManager
                        .getApplicationInfo(
                            packageName,
                            PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong()),
                        ).enabled,
                ) { "system_app_readback_disabled" }
                restored++
            }.onFailure { errors += "restore_system_app:$packageName" }
        }
        return Result(restored, errors)
    }
}
