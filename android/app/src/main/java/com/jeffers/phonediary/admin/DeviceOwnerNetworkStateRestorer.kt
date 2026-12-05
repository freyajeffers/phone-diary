package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import com.jeffers.phonediary.network.NetworkTeardownPolicy
import com.jeffers.phonediary.network.PrivateDnsManager

/** Clears network and reset controls before Device Owner removal. */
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
        val baseline = state.privateDnsBaseline
        if (!state.privateDnsCaptured || baseline == null) return listOf("private_dns_baseline_unavailable")
        return if (
            PrivateDnsManager.restoreBaseline(
                context,
                baseline.mode,
                baseline.host,
            )
        ) {
            PrivateDnsManager.clearLocalState(context)
            emptyList()
        } else {
            listOf("restore_private_dns")
        }
    }

    fun restoreVpn(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val state = DeviceOwnerStateLedger.read(context)
        val baseline = state.vpnBaseline
        if (!state.vpnCaptured || baseline == null) return listOf("vpn_baseline_unavailable")
        val plan =
            NetworkTeardownPolicy.fromBaselines(
                privateDns = state.privateDnsBaseline ?: return listOf("private_dns_baseline_unavailable"),
                vpn = baseline,
                frp = state.frpBaseline ?: return listOf("frp_baseline_unavailable"),
            )
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        return runCatching {
            manager.setAlwaysOnVpnPackage(
                admin,
                plan.vpnPackage,
                plan.vpnLockdown,
                plan.vpnAllowlist,
            )
            check(manager.getAlwaysOnVpnPackage(admin) == baseline.packageName) {
                "package_readback_mismatch"
            }
            check(manager.isAlwaysOnVpnLockdownEnabled(admin) == baseline.lockdown) {
                "lockdown_readback_mismatch"
            }
            check(manager.getAlwaysOnVpnLockdownWhitelist(admin).orEmpty() == baseline.lockdownAllowlist) {
                "allowlist_readback_mismatch"
            }
        }.fold({ emptyList() }, { listOf("restore_vpn") })
    }

    fun restoreFrp(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.requiresFrpRestore()) return emptyList()
        val baseline = state.frpBaseline
        if (!state.frpCaptured || baseline == null) return listOf("frp_baseline_unavailable")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        return runCatching {
            val policy =
                android.app.admin.FactoryResetProtectionPolicy
                    .Builder()
                    .setFactoryResetProtectionAccounts(baseline.accountIds)
                    .setFactoryResetProtectionEnabled(baseline.enabled)
                    .build()
            manager.setFactoryResetProtectionPolicy(admin, policy)
            val restored = checkNotNull(manager.getFactoryResetProtectionPolicy(admin))
            check(restored.isFactoryResetProtectionEnabled == baseline.enabled) {
                "factory_reset_protection_enabled_readback_mismatch"
            }
            check(restored.factoryResetProtectionAccounts == baseline.accountIds) {
                "factory_reset_protection_accounts_readback_mismatch"
            }
        }.fold({ emptyList() }, { listOf("restore_frp") })
    }
}
