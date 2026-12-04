package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.app.admin.FactoryResetProtectionPolicy
import android.content.Context

/** Restores only network and reset state captured before managed-device policy application. */
object DeviceOwnerNetworkStateRestorer {
    fun restoreNetwork(context: Context): List<String> =
        listOf(
            restorePrivateDns(context),
            restoreVpn(context),
            restoreFrp(context),
        ).flatten()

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
}
