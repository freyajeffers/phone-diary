package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.app.admin.FactoryResetProtectionPolicy
import android.content.Context
import android.os.Build

/** Restores only state captured before Phone Diary applied a managed-device policy. */
object DeviceOwnerStateRestorer {
    fun restore(context: Context): List<String> = restorePackages(context) + restoreRestrictions(context)

    fun restorePackages(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        val state = DeviceOwnerStateLedger.read(context)
        val errors = mutableListOf<String>()

        state.packageBaselines.forEach { baseline ->
            runCatching { manager.setApplicationHidden(admin, baseline.packageName, baseline.hidden) }
                .onFailure { errors += "restore_hidden:${baseline.packageName}" }
            runCatching { manager.setUninstallBlocked(admin, baseline.packageName, baseline.uninstallBlocked) }
                .onFailure { errors += "restore_uninstall:${baseline.packageName}" }
            runCatching {
                val refused =
                    manager.setPackagesSuspended(
                        admin,
                        arrayOf(baseline.packageName),
                        baseline.suspended,
                    )
                if (refused.contains(baseline.packageName)) error("package_refused")
            }.onFailure { errors += "restore_suspended:${baseline.packageName}" }
        }

        if (state.userControlCaptured && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                manager.setUserControlDisabledPackages(
                    admin,
                    state.baselineUserControlDisabledPackages.toList(),
                )
            }.onFailure { errors += "restore_user_control" }
        }
        return errors
    }

    fun restoreRestrictions(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.restrictionsCaptured) return emptyList()
        val current =
            runCatching { manager.getUserRestrictions(admin).keySet() }
                .getOrDefault(emptySet())
        val plan =
            DeviceOwnerStateLedger.restrictionRestorePlan(
                current,
                state.baselineRestrictions,
                state.managedRestrictions,
            )
        val errors = mutableListOf<String>()
        plan.clear.forEach { restriction ->
            runCatching { manager.clearUserRestriction(admin, restriction) }
                .onFailure { errors += "clear_restriction:$restriction" }
        }
        plan.restore.forEach { restriction ->
            runCatching { manager.addUserRestriction(admin, restriction) }
                .onFailure { errors += "restore_restriction:$restriction" }
        }
        return errors
    }

    fun restorePolicySettings(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val state = DeviceOwnerStateLedger.read(context)
        val admin = PhoneDiaryAdmin.component(context)
        val errors = mutableListOf<String>()
        if (state.autoTimeCaptured) {
            runCatching {
                manager.setAutoTimeEnabled(admin, state.baselineAutoTimeEnabled)
                check(manager.getAutoTimeEnabled(admin) == state.baselineAutoTimeEnabled)
            }.onFailure { errors += "restore_auto_time" }
        }
        if (state.autoTimeZoneCaptured) {
            runCatching {
                manager.setAutoTimeZoneEnabled(admin, state.baselineAutoTimeZoneEnabled)
                check(manager.getAutoTimeZoneEnabled(admin) == state.baselineAutoTimeZoneEnabled)
            }.onFailure { errors += "restore_auto_time_zone" }
        }
        return errors
    }

    fun restoreLockTaskPackages(context: Context): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.lockTaskCaptured) return true
        return runCatching {
            val admin = PhoneDiaryAdmin.component(context)
            manager.setLockTaskPackages(admin, state.baselineLockTaskPackages.toTypedArray())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && state.lockTaskFeaturesCaptured) {
                manager.setLockTaskFeatures(admin, state.baselineLockTaskFeatures)
                check(manager.getLockTaskFeatures(admin) == state.baselineLockTaskFeatures)
            }
            true
        }.getOrDefault(false)
    }

    fun restoreNetwork(context: Context): List<String> = restoreNetworkParts(context).flatten()

    private fun restoreNetworkParts(context: Context): List<List<String>> =
        listOf(
            restorePrivateDns(context),
            restoreVpn(context),
            restoreFrp(context),
        )

    fun restorePrivateDns(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.privateDnsCaptured) return emptyList()
        val baseline = state.privateDnsBaseline ?: return listOf("private_dns_baseline_unavailable")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        return when (baseline.mode) {
            DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC ->
                runCatching {
                    manager.setGlobalPrivateDnsModeOpportunistic(admin)
                    check(manager.getGlobalPrivateDnsMode(admin) == baseline.mode) { "readback_mismatch" }
                }.fold({ emptyList() }, { listOf("restore_private_dns_opportunistic") })
            DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME ->
                if (baseline.host.isNullOrBlank()) {
                    listOf("private_dns_hostname_baseline_unavailable")
                } else {
                    runCatching {
                        val result = manager.setGlobalPrivateDnsModeSpecifiedHost(admin, baseline.host)
                        check(result == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR) { "set_result_$result" }
                        check(manager.getGlobalPrivateDnsMode(admin) == baseline.mode) { "readback_mismatch" }
                        check(manager.getGlobalPrivateDnsHost(admin) == baseline.host) { "host_readback_mismatch" }
                    }.fold({ emptyList() }, { listOf("restore_private_dns_hostname") })
                }
            DevicePolicyManager.PRIVATE_DNS_MODE_OFF ->
                if (runCatching { manager.getGlobalPrivateDnsMode(admin) }.getOrNull() == baseline.mode) {
                    emptyList()
                } else {
                    listOf("private_dns_off_unrestorable")
                }
            else -> listOf("private_dns_mode_unavailable")
        }
    }

    fun restoreVpn(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.vpnCaptured) return emptyList()
        val baseline = state.vpnBaseline ?: return listOf("vpn_baseline_unavailable")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        return runCatching {
            manager.setAlwaysOnVpnPackage(
                admin,
                baseline.packageName,
                baseline.lockdown,
                baseline.lockdownAllowlist,
            )
            check(manager.getAlwaysOnVpnPackage(admin) == baseline.packageName) { "package_readback_mismatch" }
            check(manager.isAlwaysOnVpnLockdownEnabled(admin) == baseline.lockdown) {
                "lockdown_readback_mismatch"
            }
            check(manager.getAlwaysOnVpnLockdownWhitelist(admin) == baseline.lockdownAllowlist) {
                "allowlist_readback_mismatch"
            }
        }.fold({ emptyList() }, { listOf("restore_vpn") })
    }

    fun restoreFrp(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.frpCaptured) return emptyList()
        val baseline = state.frpBaseline ?: return listOf("frp_baseline_unavailable")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        return runCatching {
            val policy =
                FactoryResetProtectionPolicy
                    .Builder()
                    .setFactoryResetProtectionAccounts(baseline.accountIds)
                    .setFactoryResetProtectionEnabled(baseline.enabled)
                    .build()
            manager.setFactoryResetProtectionPolicy(admin, policy)
            val restored = manager.getFactoryResetProtectionPolicy(admin)
            check(
                (restored == null && !baseline.enabled && baseline.accountIds.isEmpty()) ||
                    (
                        restored != null &&
                            restored.isFactoryResetProtectionEnabled == baseline.enabled &&
                            restored.factoryResetProtectionAccounts == baseline.accountIds
                    ),
            ) { "factory_reset_protection_readback_mismatch" }
        }.fold({ emptyList() }, { listOf("restore_frp") })
    }

    fun restoreSystemApps(context: Context): Int {
        if (!DeviceOwnerGuard.isOwner(context)) return 0
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return 0
        val admin = PhoneDiaryAdmin.component(context)
        val current =
            runCatching {
                context.packageManager
                    .getInstalledApplications(
                        android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES or
                            android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS,
                    ).associateBy { it.packageName }
            }.getOrDefault(emptyMap())
        var restored = 0
        DeviceOwnerStateLedger
            .read(context)
            .systemAppBaselines
            .filter { it.enabled && current[it.packageName]?.enabled == false }
            .forEach { baseline ->
                runCatching {
                    manager.enableSystemApp(admin, baseline.packageName)
                    restored++
                }
            }
        return restored
    }
}
