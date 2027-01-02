package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.UpdateStatusState
import com.jeffers.phonediary.data.UpdateStatusStore

/** Distinguishes confirmed ownership from unavailable or partially readable platform state. */
enum class DeviceOwnerStatusReadState {
    CONFIRMED_OWNER,
    CONFIRMED_DEVICE_ADMIN,
    CONFIRMED_UNMANAGED,
    OWNER_STATUS_UNAVAILABLE,
    OWNER_STATUS_PARTIAL,
}

/** Snapshot used by the child's transparency screen; it contains state, not captured content. */
data class DeviceOwnerStatus(
    val isOwner: Boolean,
    /** True when the app holds device-admin even if it is not the Device Owner. */
    val isDeviceAdmin: Boolean = false,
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
    val browserBundle: String = "",
    val updatePolicy: String = "",
    val readState: DeviceOwnerStatusReadState =
        if (isOwner) DeviceOwnerStatusReadState.CONFIRMED_OWNER else DeviceOwnerStatusReadState.CONFIRMED_UNMANAGED,
    val readErrors: List<String> = emptyList(),
) {
    val isConfirmedOwner: Boolean
        get() = isOwner && readState == DeviceOwnerStatusReadState.CONFIRMED_OWNER

    val affiliationVerified: Boolean
        get() =
            isOwner &&
                !expectedAffiliationId.isNullOrBlank() &&
                expectedAffiliationId in affiliationIds

    companion object {
        fun loading(): DeviceOwnerStatus =
            DeviceOwnerStatus(
                isOwner = false,
                restrictions = emptyList(),
                uninstallBlocked = false,
                userControlDisabled = false,
                suspendedPackages = emptyList(),
                hiddenPackages = emptyList(),
                lockTaskPackages = emptyList(),
                privateDns = "",
                vpn = "",
                frpAccounts = 0,
                readState = DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE,
                readErrors = listOf("status_loading"),
            )
    }
}

object DeviceOwnerStatusRefresh {
    fun shouldRefresh(event: Lifecycle.Event): Boolean = event == Lifecycle.Event.ON_RESUME
}

object DeviceOwnerStatusReader {
    fun read(context: Context): DeviceOwnerStatus {
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return unavailableStatus()
        val isOwner =
            runCatching { manager.isDeviceOwnerApp(context.packageName) }
                .getOrElse { return unavailableStatus() }
        val isAdmin =
            runCatching { manager.isAdminActive(PhoneDiaryAdmin.component(context)) }
                .getOrElse { false }
        if (!isOwner && !isAdmin) return unmanagedStatus()
        // A device admin that is not the Device Owner cannot release the phone locally:
        // `clearDeviceOwnerApp` is the only operation that ends management and it needs the
        // owner role. The card is still shown, because the phone is managed and the parent
        // portal path is the answer; it is the local action that must stay off.
        if (!isOwner) return deviceAdminOnlyStatus()
        return managedStatus(context, manager)
    }

    private fun unmanagedStatus() =
        DeviceOwnerStatus(
            isOwner = false,
            isDeviceAdmin = false,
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

    /**
     * The app is a device administrator but not the Device Owner.
     *
     * Management is real — the admin component is active — but the local release path
     * (`clearDeviceOwnerApp`) needs the owner role, so this is not a state the phone can
     * resolve itself. The card says so instead of offering a button that would fail.
     */
    private fun deviceAdminOnlyStatus() =
        DeviceOwnerStatus(
            isOwner = false,
            isDeviceAdmin = true,
            restrictions = emptyList(),
            uninstallBlocked = false,
            userControlDisabled = false,
            suspendedPackages = emptyList(),
            hiddenPackages = emptyList(),
            lockTaskPackages = emptyList(),
            privateDns = "",
            vpn = "",
            frpAccounts = 0,
            readState = DeviceOwnerStatusReadState.CONFIRMED_DEVICE_ADMIN,
        )

    private fun unavailableStatus() =
        DeviceOwnerStatus(
            isOwner = false,
            restrictions = emptyList(),
            uninstallBlocked = false,
            userControlDisabled = false,
            suspendedPackages = emptyList(),
            hiddenPackages = emptyList(),
            lockTaskPackages = emptyList(),
            privateDns = "",
            vpn = "",
            frpAccounts = 0,
            readState = DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE,
            readErrors = listOf("device_policy_service"),
        )

    private data class PackageState(
        val suspended: List<String>,
        val hidden: List<String>,
        val userControlDisabled: Boolean,
    )

    private data class NetworkState(
        val privateDns: String,
        val vpn: String,
        val frpAccounts: Int,
    )

    private data class PolicyState(
        val restrictions: List<String>,
        val uninstallBlocked: Boolean,
        val lockTaskPackages: List<String>,
        val hardeningProfile: ManagedDevicePolicy.HardeningProfile?,
        val affiliationIds: Set<String>,
        val updateStatus: UpdateStatusState,
        val browserBundle: String,
        val updatePolicy: String,
    )

    private fun readPackageState(
        context: Context,
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        readErrors: MutableList<String>,
    ): PackageState {
        val packageManager = context.packageManager
        // The inventory includes packages stripped from this user, with their data kept. Only
        // the suspension read needs them filtered: they cannot be suspended, and asking makes
        // the platform throw (PackageSuspension).
        val flags =
            PackageManager.ApplicationInfoFlags.of(
                (PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS).toLong(),
            )
        val packages =
            runCatching { packageManager.getInstalledApplications(flags) }
                .onFailure { readErrors += "package_inventory" }
                .getOrDefault(emptyList())
        val suspension =
            PackageSuspension.read(
                packages = packages,
                applicationId = context.packageName,
                isSuspended = packageManager::isPackageSuspended,
            )
        readErrors += suspension.readErrors
        val suspended = suspension.suspended
        val hidden =
            packages.mapNotNull { info ->
                if (info.packageName == context.packageName) {
                    null
                } else {
                    runCatching {
                        if (manager.isApplicationHidden(admin, info.packageName)) info.packageName else null
                    }.onFailure { readErrors += "hidden:${info.packageName}" }.getOrNull()
                }
            }
        val userControlDisabled =
            if (UserControlSupport.available()) {
                runCatching {
                    manager
                        .getUserControlDisabledPackages(admin)
                        .contains(context.packageName)
                }.onFailure { readErrors += "user_control" }.getOrDefault(false)
            } else {
                false
            }
        return PackageState(suspended.sorted(), hidden.sorted(), userControlDisabled)
    }

    private fun readNetworkState(
        context: Context,
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        readErrors: MutableList<String>,
    ): NetworkState {
        val privateDnsMode =
            runCatching { Settings.Global.getString(context.contentResolver, "private_dns_mode").orEmpty() }
                .onFailure { readErrors += "private_dns" }
                .getOrDefault("")
        val privateDnsHost =
            runCatching { Settings.Global.getString(context.contentResolver, "private_dns_specifier").orEmpty() }
                .onFailure { readErrors += "private_dns" }
                .getOrDefault("")
        val vpnPackage =
            runCatching { manager.getAlwaysOnVpnPackage(admin).orEmpty() }
                .onFailure { readErrors += "vpn" }
                .getOrDefault("")
        val vpnLockdown =
            runCatching { manager.isAlwaysOnVpnLockdownEnabled(admin) }
                .onFailure { readErrors += "vpn" }
                .getOrDefault(false)
        val frpAccounts =
            readFrpAccountCount(manager, admin)
                ?: run {
                    readErrors += "frp"
                    0
                }
        return NetworkState(
            privateDns =
                when {
                    privateDnsHost.isNotBlank() -> "locked to $privateDnsHost"
                    privateDnsMode == "opportunistic" -> "automatic (opportunistic)"
                    else -> privateDnsMode.ifBlank { "automatic" }
                },
            vpn = if (vpnPackage.isBlank()) "" else "$vpnPackage (lockdown=$vpnLockdown)",
            frpAccounts = frpAccounts,
        )
    }

    private fun readPolicyState(
        context: Context,
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        readErrors: MutableList<String>,
    ): PolicyState {
        val affiliationIds =
            runCatching { manager.getAffiliationIds(admin) }
                .onFailure { readErrors += "affiliation" }
                .getOrDefault(emptySet())
        val hardeningProfile =
            runCatching {
                PolicyStore(context).load()?.let { ManagedDevicePolicy.fromBody(it.body).hardeningProfile }
            }.onFailure { readErrors += "policy" }.getOrNull()
        val updateStatus =
            runCatching { UpdateStatusStore(context).state() }
                .onFailure { readErrors += "update_status" }
                .getOrDefault(UpdateStatusState())
        val managed =
            runCatching { PolicyStore(context).load()?.let { ManagedDevicePolicy.fromBody(it.body) } }
                .onFailure { readErrors += "policy" }
                .getOrNull()
        val restrictions =
            runCatching { manager.getUserRestrictions(admin).keySet().sorted() }
                .onFailure { readErrors += "restrictions" }
                .getOrDefault(emptyList())
        val uninstallBlocked =
            runCatching { manager.isUninstallBlocked(admin, context.packageName) }
                .onFailure { readErrors += "uninstall_block" }
                .getOrDefault(false)
        val lockTaskPackages =
            runCatching { manager.getLockTaskPackages(admin).toList().sorted() }
                .onFailure { readErrors += "lock_task" }
                .getOrDefault(emptyList())
        return PolicyState(
            restrictions,
            uninstallBlocked,
            lockTaskPackages,
            hardeningProfile,
            affiliationIds,
            updateStatus,
            managed
                ?.browserPolicy
                ?.effectivePackages()
                ?.sorted()
                ?.joinToString()
                .orEmpty(),
            managed
                ?.osUpdate
                ?.let { policy ->
                    when (policy.mode) {
                        ManagedDevicePolicyGuardrails.OsUpdateMode.AUTOMATIC -> "automatic"
                        ManagedDevicePolicyGuardrails.OsUpdateMode.WINDOWED ->
                            "windowed ${policy.effectiveWindow().start}–${policy.effectiveWindow().end}"
                        ManagedDevicePolicyGuardrails.OsUpdateMode.FREEZE -> "frozen"
                    }
                }.orEmpty(),
        )
    }

    private fun managedStatus(
        context: Context,
        manager: DevicePolicyManager,
    ): DeviceOwnerStatus {
        val readErrors = mutableListOf<String>()
        val admin = PhoneDiaryAdmin.component(context)
        val packageState = readPackageState(context, manager, admin, readErrors)
        val networkState = readNetworkState(context, manager, admin, readErrors)
        val policyState = readPolicyState(context, manager, admin, readErrors)
        val distinctErrors = readErrors.distinct()
        return DeviceOwnerStatus(
            isOwner = true,
            isDeviceAdmin = true,
            restrictions = policyState.restrictions,
            uninstallBlocked = policyState.uninstallBlocked,
            userControlDisabled = packageState.userControlDisabled,
            suspendedPackages = packageState.suspended,
            hiddenPackages = packageState.hidden,
            lockTaskPackages = policyState.lockTaskPackages,
            privateDns = networkState.privateDns,
            vpn = networkState.vpn,
            frpAccounts = networkState.frpAccounts,
            hardeningProfile = policyState.hardeningProfile,
            affiliationIds = policyState.affiliationIds,
            expectedAffiliationId = DeviceOwnerDecision.AFFILIATION_ID,
            updateStatus = policyState.updateStatus,
            browserBundle = policyState.browserBundle,
            updatePolicy = policyState.updatePolicy,
            readState =
                if (distinctErrors.isEmpty()) {
                    DeviceOwnerStatusReadState.CONFIRMED_OWNER
                } else {
                    DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL
                },
            readErrors = distinctErrors,
        )
    }

    private fun readFrpAccountCount(
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
    ): Int? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                manager
                    .getFactoryResetProtectionPolicy(admin)
                    ?.factoryResetProtectionAccounts
                    ?.size ?: 0
            }.getOrNull()
        } else {
            0
        }
}
