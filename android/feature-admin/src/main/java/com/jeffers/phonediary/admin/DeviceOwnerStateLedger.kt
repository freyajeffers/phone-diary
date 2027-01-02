package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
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
    val frpSupported: Boolean = true,
    val systemAppBaselines: List<DeviceOwnerSystemAppBaseline> = emptyList(),
    val systemAppsCaptured: Boolean = false,
    val packageBaselinesCaptured: Boolean = false,
)

fun DeviceOwnerManagedState.requiresFrpRestore(): Boolean = frpCaptured && frpSupported

data class RestrictionRestorePlan(
    val clear: Set<String>,
    val restore: Set<String>,
)

fun policyBaselineState(
    state: DeviceOwnerManagedState,
    observedRestrictions: Set<String>,
    requestedManagedRestrictions: Set<String>,
): DeviceOwnerManagedState {
    val newlyManaged = requestedManagedRestrictions - state.managedRestrictions
    val baselineRestrictions =
        if (state.restrictionsCaptured) {
            state.baselineRestrictions + observedRestrictions.intersect(newlyManaged)
        } else {
            observedRestrictions
        }
    return state.copy(
        baselineRestrictions = baselineRestrictions,
        managedRestrictions = state.managedRestrictions + requestedManagedRestrictions,
        restrictionsCaptured = true,
    )
}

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
    ): Set<String> = baselinePackages - applicationId

    fun restrictionRestorePlan(
        current: Set<String>,
        baseline: Set<String>,
        managed: Set<String>,
    ): RestrictionRestorePlan =
        RestrictionRestorePlan(
            clear = current.intersect(managed).subtract(baseline),
            restore = baseline.intersect(managed).subtract(current),
        )

    fun baselinesReady(
        state: DeviceOwnerManagedState,
        requireUserControl: Boolean,
    ): Boolean =
        state.restrictionsCaptured &&
            (!requireUserControl || state.userControlCaptured) &&
            state.lockTaskCaptured &&
            state.lockTaskFeaturesCaptured &&
            state.autoTimeCaptured &&
            state.autoTimeZoneCaptured &&
            state.privateDnsCaptured &&
            state.vpnCaptured &&
            state.frpCaptured &&
            state.systemAppsCaptured &&
            state.packageBaselinesCaptured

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
    ): Boolean {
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
            if (state.userControlCaptured || !UserControlSupport.available()) {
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
        if (
            observedRestrictions == null ||
            observedUserControl == null ||
            observedLockTaskPackages == null ||
            observedLockTaskFeatures == null ||
            observedAutoTime == null ||
            observedAutoTimeZone == null
        ) {
            return false
        }
        val updatedPolicy =
            policyBaselineState(
                state,
                observedRestrictions,
                managedRestrictions,
            )
        write(
            context,
            state.copy(
                baselineRestrictions = updatedPolicy.baselineRestrictions,
                managedRestrictions = updatedPolicy.managedRestrictions,
                restrictionsCaptured = updatedPolicy.restrictionsCaptured,
                baselineUserControlDisabledPackages = observedUserControl,
                userControlCaptured = true,
                baselineLockTaskPackages = observedLockTaskPackages,
                lockTaskCaptured = true,
                baselineLockTaskFeatures = observedLockTaskFeatures,
                lockTaskFeaturesCaptured = true,
                baselineAutoTimeEnabled = observedAutoTime,
                autoTimeCaptured = true,
                baselineAutoTimeZoneEnabled = observedAutoTimeZone,
                autoTimeZoneCaptured = true,
            ),
        )
        return true
    }

    fun captureNetworkBaselines(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
    ): Boolean {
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
        val frpCapture =
            if (state.frpCaptured) {
                state.frpBaseline?.let { it to state.frpSupported }
            } else {
                runCatching {
                    val policy = manager.getFactoryResetProtectionPolicy(admin)
                    DeviceOwnerFrpBaseline(
                        enabled = policy?.isFactoryResetProtectionEnabled == true,
                        accountIds = policy?.factoryResetProtectionAccounts.orEmpty(),
                    ) to true
                }.getOrElse { error ->
                    if (error is UnsupportedOperationException) {
                        DeviceOwnerFrpBaseline() to false
                    } else {
                        null
                    }
                }
            }
        val frp = frpCapture?.first
        val frpSupported = frpCapture?.second ?: return false
        if (privateDns == null || vpn == null || frp == null) return false
        write(
            context,
            state.copy(
                privateDnsBaseline = privateDns,
                privateDnsCaptured = true,
                vpnBaseline = vpn,
                vpnCaptured = true,
                frpBaseline = frp,
                frpCaptured = true,
                frpSupported = frpSupported,
            ),
        )
        return true
    }

    fun captureSystemAppBaselines(context: Context): Boolean {
        val state = read(context)
        if (state.systemAppsCaptured) return true
        val baselines =
            runCatching {
                context.packageManager
                    .getInstalledApplications(
                        PackageManager.ApplicationInfoFlags.of(
                            (PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS)
                                .toLong(),
                        ),
                    ).filter { info ->
                        (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    }.map { info -> DeviceOwnerSystemAppBaseline(info.packageName, info.enabled) }
            }.getOrNull() ?: return false
        write(context, state.copy(systemAppBaselines = baselines, systemAppsCaptured = true))
        return true
    }

    fun capturePackageBaselines(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
        packageNames: Set<String>,
    ): Boolean {
        val state = read(context)
        if (packageNames.isEmpty()) {
            if (!state.packageBaselinesCaptured) {
                write(context, packageBaselineCaptureState(state, packageNames))
            }
            return true
        }
        val previous = if (state.packageBaselinesCaptured) state.packageBaselines else emptyList()
        val existingNames = previous.map { it.packageName }.toSet()
        val userControlDisabled =
            if (UserControlSupport.available()) {
                runCatching { manager.getUserControlDisabledPackages(admin).toSet() }.getOrNull() ?: return false
            } else {
                emptySet()
            }
        var captureFailed = false
        val incoming =
            buildList {
                packageNames
                    .asSequence()
                    .filter { it !in existingNames }
                    .forEach { packageName ->
                        // A stripped or removed package cannot be hidden, unsuspended or restored.
                        // Recording it would leave offboarding a suspension to replay for a package
                        // that no longer exists, and the read-back for it would never match.
                        val installed = InstalledPackage.state(context.packageManager, packageName)
                        if (installed == PackageInstallState.NOT_INSTALLED) {
                            return@forEach
                        }
                        val hidden =
                            runCatching { manager.isApplicationHidden(admin, packageName) }.getOrNull()
                        val uninstallBlocked =
                            runCatching { manager.isUninstallBlocked(admin, packageName) }.getOrNull()
                        val suspended =
                            PackageSuspension.readState(packageName, context.packageManager::isPackageSuspended)
                        if (
                            installed != PackageInstallState.INSTALLED ||
                            hidden == null ||
                            uninstallBlocked == null ||
                            suspended == null
                        ) {
                            captureFailed = true
                            return@forEach
                        }
                        add(
                            DeviceOwnerPackageBaseline(
                                packageName = packageName,
                                hidden = hidden,
                                uninstallBlocked = uninstallBlocked,
                                suspended = suspended,
                                userControlDisabled = packageName in userControlDisabled,
                            ),
                        )
                    }
            }
        if (captureFailed) return false
        write(
            context,
            state.copy(
                packageBaselines = mergePackageBaselines(previous, incoming),
                packageBaselinesCaptured = true,
            ),
        )
        return true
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

fun packageBaselineCaptureState(
    state: DeviceOwnerManagedState,
    packageNames: Set<String>,
): DeviceOwnerManagedState =
    state.copy(
        packageBaselinesCaptured = state.packageBaselinesCaptured || packageNames.isEmpty(),
    )
