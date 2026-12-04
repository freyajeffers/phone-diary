package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class DeviceOwnerPackageBaseline(
    val packageName: String,
    val hidden: Boolean,
    val uninstallBlocked: Boolean,
    val suspended: Boolean,
    val userControlDisabled: Boolean,
)

@Serializable
data class DeviceOwnerPrivateDnsBaseline(
    val mode: Int,
    val host: String? = null,
)

@Serializable
data class DeviceOwnerVpnBaseline(
    val packageName: String? = null,
    val lockdown: Boolean = false,
    val lockdownAllowlist: Set<String> = emptySet(),
)

@Serializable
data class DeviceOwnerFrpBaseline(
    val enabled: Boolean = false,
    val accountIds: List<String> = emptyList(),
)

@Serializable
data class DeviceOwnerSystemAppBaseline(
    val packageName: String,
    val enabled: Boolean,
)

@Serializable
data class DeviceOwnerManagedState(
    val packageBaselines: List<DeviceOwnerPackageBaseline> = emptyList(),
    val baselineRestrictions: Set<String> = emptySet(),
    val managedRestrictions: Set<String> = emptySet(),
    val restrictionsCaptured: Boolean = false,
    val baselineUserControlDisabledPackages: Set<String> = emptySet(),
    val userControlCaptured: Boolean = false,
    val baselineLockTaskPackages: Set<String> = emptySet(),
    val lockTaskCaptured: Boolean = false,
    val baselineLockTaskFeatures: Int = 0,
    val lockTaskFeaturesCaptured: Boolean = false,
    val baselineAutoTimeEnabled: Boolean = false,
    val autoTimeCaptured: Boolean = false,
    val baselineAutoTimeZoneEnabled: Boolean = false,
    val autoTimeZoneCaptured: Boolean = false,
    val privateDnsBaseline: DeviceOwnerPrivateDnsBaseline? = null,
    val privateDnsCaptured: Boolean = false,
    val vpnBaseline: DeviceOwnerVpnBaseline? = null,
    val vpnCaptured: Boolean = false,
    val frpBaseline: DeviceOwnerFrpBaseline? = null,
    val frpCaptured: Boolean = false,
    val systemAppBaselines: List<DeviceOwnerSystemAppBaseline> = emptyList(),
    val systemAppsCaptured: Boolean = false,
)

data class RestrictionRestorePlan(
    val clear: Set<String>,
    val restore: Set<String>,
)

/** Captures managed-device state before Phone Diary applies a policy. */
object DeviceOwnerStateLedger {
    private const val PREFS = "device_owner_managed_state"
    private const val STATE = "state"
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    fun mergePackageBaselines(
        existing: List<DeviceOwnerPackageBaseline>,
        incoming: List<DeviceOwnerPackageBaseline>,
    ): List<DeviceOwnerPackageBaseline> {
        val merged = LinkedHashMap<String, DeviceOwnerPackageBaseline>()
        (existing + incoming).forEach { baseline -> merged.putIfAbsent(baseline.packageName, baseline) }
        return merged.values.toList()
    }

    fun packageControlTargets(
        installedPackages: Set<String>,
        baselinePackages: Set<String>,
        applicationId: String,
    ): Set<String> = (installedPackages + baselinePackages) - applicationId

    fun restrictionRestorePlan(
        current: Set<String>,
        baseline: Set<String>,
        managed: Set<String>,
    ): RestrictionRestorePlan =
        RestrictionRestorePlan(
            clear = current.intersect(managed).subtract(baseline),
            restore = baseline.intersect(managed).subtract(current),
        )

    fun read(context: Context): DeviceOwnerManagedState =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(STATE, null)
            ?.let { raw -> runCatching { json.decodeFromString<DeviceOwnerManagedState>(raw) }.getOrNull() }
            ?: DeviceOwnerManagedState()

    fun capturePolicyBaseline(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
        managedRestrictions: Set<String>,
    ) {
        val state = read(context)
        val observedRestrictions =
            if (state.restrictionsCaptured) {
                state.baselineRestrictions
            } else {
                runCatching { manager.getUserRestrictions(admin).keySet() }
                    .getOrNull()
                    ?.intersect(managedRestrictions)
            }
        val observedUserControl =
            if (state.userControlCaptured || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                state.baselineUserControlDisabledPackages
            } else {
                runCatching { manager.getUserControlDisabledPackages(admin).toSet() }.getOrNull()
            }
        val observedLockTaskPackages =
            if (state.lockTaskCaptured) {
                state.baselineLockTaskPackages
            } else {
                runCatching { manager.getLockTaskPackages(admin).toSet() }.getOrNull()
            }
        val observedLockTaskFeatures =
            if (state.lockTaskFeaturesCaptured) {
                state.baselineLockTaskFeatures
            } else {
                runCatching { manager.getLockTaskFeatures(admin) }.getOrNull()
            }
        val observedAutoTime =
            if (state.autoTimeCaptured) {
                state.baselineAutoTimeEnabled
            } else {
                runCatching { manager.getAutoTimeEnabled(admin) }.getOrNull()
            }
        val observedAutoTimeZone =
            if (state.autoTimeZoneCaptured) {
                state.baselineAutoTimeZoneEnabled
            } else {
                runCatching { manager.getAutoTimeZoneEnabled(admin) }.getOrNull()
            }
        write(
            context,
            state.copy(
                baselineRestrictions = observedRestrictions ?: state.baselineRestrictions,
                managedRestrictions =
                    if (state.restrictionsCaptured) state.managedRestrictions else managedRestrictions,
                restrictionsCaptured = state.restrictionsCaptured || observedRestrictions != null,
                baselineUserControlDisabledPackages = observedUserControl ?: state.baselineUserControlDisabledPackages,
                userControlCaptured =
                    state.userControlCaptured ||
                        (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || observedUserControl != null),
                baselineLockTaskPackages = observedLockTaskPackages ?: state.baselineLockTaskPackages,
                lockTaskCaptured = state.lockTaskCaptured || observedLockTaskPackages != null,
                baselineLockTaskFeatures = observedLockTaskFeatures ?: state.baselineLockTaskFeatures,
                lockTaskFeaturesCaptured = state.lockTaskFeaturesCaptured || observedLockTaskFeatures != null,
                baselineAutoTimeEnabled = observedAutoTime ?: state.baselineAutoTimeEnabled,
                autoTimeCaptured = state.autoTimeCaptured || observedAutoTime != null,
                baselineAutoTimeZoneEnabled = observedAutoTimeZone ?: state.baselineAutoTimeZoneEnabled,
                autoTimeZoneCaptured = state.autoTimeZoneCaptured || observedAutoTimeZone != null,
            ),
        )
    }

    fun captureNetworkBaselines(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
    ) {
        val state = read(context)
        val privateDns =
            if (state.privateDnsCaptured) {
                state.privateDnsBaseline
            } else {
                runCatching {
                    DeviceOwnerPrivateDnsBaseline(
                        mode = manager.getGlobalPrivateDnsMode(admin),
                        host = manager.getGlobalPrivateDnsHost(admin),
                    )
                }.getOrNull()
            }
        val vpn =
            if (state.vpnCaptured) {
                state.vpnBaseline
            } else {
                runCatching {
                    DeviceOwnerVpnBaseline(
                        packageName = manager.getAlwaysOnVpnPackage(admin),
                        lockdown = manager.isAlwaysOnVpnLockdownEnabled(admin),
                        lockdownAllowlist = manager.getAlwaysOnVpnLockdownWhitelist(admin).orEmpty(),
                    )
                }.getOrNull()
            }
        val frp =
            if (state.frpCaptured) {
                state.frpBaseline
            } else {
                runCatching {
                    val policy = manager.getFactoryResetProtectionPolicy(admin)
                    DeviceOwnerFrpBaseline(
                        enabled = policy?.isFactoryResetProtectionEnabled == true,
                        accountIds = policy?.factoryResetProtectionAccounts.orEmpty(),
                    )
                }.getOrNull()
            }
        write(
            context,
            state.copy(
                privateDnsBaseline = privateDns,
                privateDnsCaptured = state.privateDnsCaptured || privateDns != null,
                vpnBaseline = vpn,
                vpnCaptured = state.vpnCaptured || vpn != null,
                frpBaseline = frp,
                frpCaptured = state.frpCaptured || frp != null,
            ),
        )
    }

    fun captureSystemAppBaselines(context: Context) {
        val state = read(context)
        if (state.systemAppsCaptured) return
        val baselines =
            runCatching {
                context.packageManager
                    .getInstalledApplications(
                        android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES or
                            android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS,
                    ).filter { info ->
                        (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    }.map { info -> DeviceOwnerSystemAppBaseline(info.packageName, info.enabled) }
            }.getOrNull() ?: return
        write(context, state.copy(systemAppBaselines = baselines, systemAppsCaptured = true))
    }

    fun capturePackageBaselines(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
        packageNames: Set<String>,
    ) {
        if (packageNames.isEmpty()) return
        val state = read(context)
        val existingNames = state.packageBaselines.map { it.packageName }.toSet()
        val incoming =
            packageNames
                .asSequence()
                .filter { it !in existingNames }
                .map { packageName ->
                    DeviceOwnerPackageBaseline(
                        packageName = packageName,
                        hidden = runCatching { manager.isApplicationHidden(admin, packageName) }.getOrDefault(false),
                        uninstallBlocked =
                            runCatching { manager.isUninstallBlocked(admin, packageName) }
                                .getOrDefault(false),
                        suspended =
                            runCatching { context.packageManager.isPackageSuspended(packageName) }
                                .getOrDefault(false),
                        userControlDisabled =
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                runCatching { manager.getUserControlDisabledPackages(admin).contains(packageName) }
                                    .getOrDefault(false)
                            } else {
                                false
                            },
                    )
                }.toList()
        write(context, state.copy(packageBaselines = mergePackageBaselines(state.packageBaselines, incoming)))
    }

    fun clear(context: Context) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(STATE)
            .apply()
    }

    private fun write(
        context: Context,
        state: DeviceOwnerManagedState,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(STATE, json.encodeToString(state))
            .apply()
    }
}
