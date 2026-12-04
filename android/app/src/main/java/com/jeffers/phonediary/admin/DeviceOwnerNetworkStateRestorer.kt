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
        if (!state.privateDnsCaptured) return emptyList()
        return if (PrivateDnsManager.clearForOffboarding(context)) {
            emptyList()
        } else {
            listOf("clear_private_dns")
        }
    }

    fun restoreVpn(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.vpnCaptured) return emptyList()
        val plan = NetworkTeardownPolicy.neutral()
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
            check(manager.getAlwaysOnVpnPackage(admin) == plan.vpnPackage) { "package_readback_mismatch" }
            check(manager.isAlwaysOnVpnLockdownEnabled(admin) == plan.vpnLockdown) {
                "lockdown_readback_mismatch"
            }
            check(manager.getAlwaysOnVpnLockdownWhitelist(admin).orEmpty().isEmpty()) {
                "allowlist_readback_mismatch"
            }
        }.fold({ emptyList() }, { listOf("clear_vpn") })
    }

    fun restoreFrp(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.frpCaptured) return emptyList()
        val plan = NetworkTeardownPolicy.neutral()
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        return runCatching {
            manager.setFactoryResetProtectionPolicy(admin, null)
            val cleared = manager.getFactoryResetProtectionPolicy(admin)
            check(
                cleared == null ||
                    (!cleared.isFactoryResetProtectionEnabled && cleared.factoryResetProtectionAccounts.isEmpty()),
            ) { "factory_reset_protection_readback_mismatch" }
            check(!plan.frpEnabled && plan.frpAccounts.isEmpty())
        }.fold({ emptyList() }, { listOf("clear_frp") })
    }
}
