package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.update.UpdateStatusState
import com.jeffers.phonediary.update.UpdateStatusStore

/** Snapshot used by the child's transparency screen; it contains state, not captured content. */
data class DeviceOwnerStatus(
    val isOwner: Boolean,
    val phase1Verified: Boolean,
    val restrictions: List<String>,
    val uninstallBlocked: Boolean,
    val userControlDisabled: Boolean,
    val suspendedPackages: List<String>,
    val hiddenPackages: List<String>,
    val lockTaskPackages: List<String>,
    val privateDns: String,
    val vpn: String,
    val frpAccounts: Int,
    val hardeningProfile: ManagedDevicePolicy.HardeningProfile? = null,
    val affiliationIds: Set<String> = emptySet(),
    val expectedAffiliationId: String? = null,
    val updateStatus: UpdateStatusState = UpdateStatusState(),
    val phase1Evidence: Boolean = false,
) {
    val affiliationVerified: Boolean
        get() =
            isOwner &&
                !expectedAffiliationId.isNullOrBlank() &&
                expectedAffiliationId in affiliationIds
}

object DeviceOwnerStatusRefresh {
    fun shouldRefresh(event: Lifecycle.Event): Boolean = event == Lifecycle.Event.ON_RESUME
}

object DeviceOwnerStatusReader {
    fun read(context: Context): DeviceOwnerStatus {
        if (!DeviceOwnerGuard.isOwner(context)) return unmanagedStatus()
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return unavailableStatus()
        return managedStatus(context, manager)
    }

    private fun unmanagedStatus() =
        DeviceOwnerStatus(
            isOwner = false,
            phase1Verified = false,
            restrictions = emptyList(),
            uninstallBlocked = false,
            userControlDisabled = false,
            suspendedPackages = emptyList(),
            hiddenPackages = emptyList(),
            lockTaskPackages = emptyList(),
            privateDns = "",
            vpn = "",
            frpAccounts = 0,
        )

    private fun unavailableStatus() =
        DeviceOwnerStatus(
            isOwner = false,
            phase1Verified = false,
            restrictions = emptyList(),
            uninstallBlocked = false,
            userControlDisabled = false,
            suspendedPackages = emptyList(),
            hiddenPackages = emptyList(),
            lockTaskPackages = emptyList(),
            privateDns = "",
            vpn = "",
            frpAccounts = 0,
        )

    private fun managedStatus(
        context: Context,
        manager: DevicePolicyManager,
    ): DeviceOwnerStatus {
        val admin = PhoneDiaryAdmin.component(context)
        val packageManager = context.packageManager
        val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS
        val packages = runCatching { packageManager.getInstalledApplications(flags) }.getOrDefault(emptyList())
        val suspended =
            packages.mapNotNull { info ->
                if (info.packageName == BuildConfig.APPLICATION_ID) {
                    null
                } else {
                    runCatching {
                        if (packageManager.isPackageSuspended(info.packageName)) info.packageName else null
                    }.getOrNull()
                }
            }
        val hidden =
            packages.mapNotNull { info ->
                if (info.packageName == BuildConfig.APPLICATION_ID) {
                    null
                } else {
                    runCatching {
                        if (manager.isApplicationHidden(admin, info.packageName)) info.packageName else null
                    }.getOrNull()
                }
            }
        val userControlDisabled =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching {
                    manager
                        .getUserControlDisabledPackages(admin)
                        .contains(BuildConfig.APPLICATION_ID)
                }.getOrDefault(false)
            } else {
                false
            }
        val privateDnsMode = Settings.Global.getString(context.contentResolver, "private_dns_mode").orEmpty()
        val privateDnsHost = Settings.Global.getString(context.contentResolver, "private_dns_specifier").orEmpty()
        val vpnPackage = runCatching { manager.getAlwaysOnVpnPackage(admin) }.getOrNull().orEmpty()
        val vpnLockdown = runCatching { manager.isAlwaysOnVpnLockdownEnabled(admin) }.getOrDefault(false)
        val frpAccounts = readFrpAccountCount(manager, admin)
        val affiliationIds = runCatching { manager.getAffiliationIds(admin) }.getOrDefault(emptySet())
        val hardeningProfile =
            runCatching {
                PolicyStore(context).load()?.let { ManagedDevicePolicy.fromBody(it.body).hardeningProfile }
            }.getOrNull()
        val updateStatus = runCatching { UpdateStatusStore(context).state() }.getOrDefault(UpdateStatusState())
        return DeviceOwnerStatus(
            isOwner = true,
            phase1Verified = DeviceOwnerFeatureGate.isPhase1Verified(context),
            restrictions = manager.getUserRestrictions(admin).keySet().sorted(),
            uninstallBlocked =
                runCatching {
                    manager.isUninstallBlocked(admin, BuildConfig.APPLICATION_ID)
                }.getOrDefault(false),
            userControlDisabled = userControlDisabled,
            suspendedPackages = suspended.sorted(),
            hiddenPackages = hidden.sorted(),
            lockTaskPackages =
                runCatching {
                    manager.getLockTaskPackages(admin).toList().sorted()
                }.getOrDefault(emptyList()),
            privateDns =
                when {
                    privateDnsHost.isNotBlank() -> "locked to $privateDnsHost"
                    privateDnsMode == "opportunistic" -> "automatic (opportunistic)"
                    else -> privateDnsMode.ifBlank { "automatic" }
                },
            vpn = if (vpnPackage.isBlank()) "" else "$vpnPackage (lockdown=$vpnLockdown)",
            frpAccounts = frpAccounts,
            hardeningProfile = hardeningProfile,
            affiliationIds = affiliationIds,
            expectedAffiliationId = DeviceOwnerDecision.AFFILIATION_ID,
            updateStatus = updateStatus,
            phase1Evidence = DeviceOwnerFeatureGate.hasPhase1Evidence(context),
        )
    }

    private fun readFrpAccountCount(
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
    ): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                manager
                    .getFactoryResetProtectionPolicy(admin)
                    ?.factoryResetProtectionAccounts
                    ?.size ?: 0
            }.getOrDefault(0)
        } else {
            0
        }
}
