package com.jeffers.phonediary.admin

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.network.AlwaysOnVpnCoordinator
import com.jeffers.phonediary.network.FrpPolicyManager
import com.jeffers.phonediary.network.PrivateDnsManager

/** Serialized Device Owner application with explicit downgrade symmetry. */
object DeviceOwnerPolicyController {
    private val applyLock = Any()
    private val managedRestrictions =
        setOf(
            DeviceOwnerRestrictions.CONFIG_DATE_TIME,
            DeviceOwnerRestrictions.SAFE_BOOT,
            DeviceOwnerRestrictions.ADD_USER,
            DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY,
            DeviceOwnerRestrictions.DEBUGGING_FEATURES,
            DeviceOwnerRestrictions.FACTORY_RESET,
            DeviceOwnerRestrictions.CONFIG_PRIVATE_DNS,
            DeviceOwnerRestrictions.CONFIG_VPN,
            DeviceOwnerRestrictions.CONFIG_TETHERING,
        )

    sealed interface Outcome {
        data object NotOwner : Outcome

        data object Phase1GateClosed : Outcome

        data class Applied(
            val restrictions: Set<String>,
        ) : Outcome

        data class Failed(
            val reason: String,
        ) : Outcome
    }

    internal fun allRequiredMutationsApplied(results: List<Boolean>): Boolean = results.all { it }

    fun apply(
        context: Context,
        policy: ManagedDevicePolicy,
        requiredCategories: Set<String> = emptySet(),
    ): Outcome =
        synchronized(applyLock) {
            if (!DeviceOwnerGuard.isOwner(context)) return@synchronized Outcome.NotOwner
            if (!DeviceOwnerFeatureGate.isPhase1Verified(context)) {
                CaptureLog.forContext(context).record(
                    "DO_POLICY_WAITING_FOR_PHASE1",
                    "Managed restrictions remain off until lifecycle verification is complete",
                )
                return@synchronized Outcome.Phase1GateClosed
            }
            runCatching { applyManagedPolicy(context, policy, requiredCategories) }
                .getOrElse { error ->
                    CaptureLog.forContext(context).record(
                        "DO_HARDENING_FAILED",
                        "Device Owner policy was not fully applied: ${error.message ?: "unknown error"}",
                    )
                    Outcome.Failed(error.message ?: error.javaClass.simpleName)
                }
        }

    private fun applyManagedPolicy(
        context: Context,
        policy: ManagedDevicePolicy,
        requiredCategories: Set<String>,
    ): Outcome {
        val manager = requireNotNull(context.getSystemService(DevicePolicyManager::class.java))
        val admin = PhoneDiaryAdmin.component(context)
        captureBaselines(context, manager, admin, policy)
        val baselineRestrictions = DeviceOwnerStateQueries.baselineRestrictions(context)
        val restrictions =
            DeviceOwnerDecision.restrictions(
                profile = policy.hardeningProfile,
                lockDebugging = policy.lockDebugging,
                lockFactoryReset = policy.lockFactoryReset,
                updaterReady = policy.autoUpdate,
                privateDnsEnabled = policy.privateDnsHost != null,
                vpnEnabled = policy.vpnPackage != null,
                tetheringLocked = policy.lockTethering,
            )
        check(applyRestrictions(manager, admin, restrictions, baselineRestrictions)) { "restriction_readback_failed" }
        val ownerMutationChecks = mutableListOf<Boolean>()
        manager.setAffiliationIds(admin, setOf(DeviceOwnerDecision.AFFILIATION_ID))
        ownerMutationChecks += manager.getAffiliationIds(admin).contains(DeviceOwnerDecision.AFFILIATION_ID)
        manager.setUninstallBlocked(admin, BuildConfig.APPLICATION_ID, true)
        ownerMutationChecks += manager.isUninstallBlocked(admin, BuildConfig.APPLICATION_ID)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val expectedUserControl =
                DeviceOwnerDecision.userControlDisabledPackages(BuildConfig.APPLICATION_ID).toSet()
            manager.setUserControlDisabledPackages(admin, expectedUserControl.toList())
            ownerMutationChecks +=
                manager
                    .getUserControlDisabledPackages(admin)
                    .toSet()
                    .containsAll(expectedUserControl)
        }
        manager.setAutoTimeEnabled(admin, true)
        ownerMutationChecks += manager.getAutoTimeEnabled(admin)
        manager.setAutoTimeZoneEnabled(admin, true)
        ownerMutationChecks += manager.getAutoTimeZoneEnabled(admin)
        check(allRequiredMutationsApplied(ownerMutationChecks)) { "device_owner_mutation_readback_failed" }
        check(applyPermissionGrants(manager, admin, context, requiredCategories)) { "permission_grant_failed" }
        if (policy.restoreSystemApps) {
            check(SystemAppController.restoreStrippedSystemAppsResult(context).errors.isEmpty()) {
                "system_app_restore_failed"
            }
        }
        check(SystemAppController.enableConfiguredSystemApps(context, policy.allowedSystemApps)) {
            "configured_system_app_failed"
        }
        check(SystemAppController.applyHiddenPackages(context, policy.hiddenSystemApps)) {
            "hidden_system_app_failed"
        }
        if (policy.focusLockTask) {
            check(DeviceOwnerFocusController.apply(context, policy.focusPackages, emergencyPackages(context))) {
                "focus_lock_task_failed"
            }
        } else {
            check(DeviceOwnerFocusController.clear(context)) { "focus_lock_task_clear_failed" }
        }
        applyNetworkPolicy(context, policy)
        DeviceOwnerScheduleCoordinator.schedule(context, policy)
        CaptureLog.forContext(context).record(
            "DO_HARDENING_APPLIED",
            "Device Owner profile ${policy.hardeningProfile.name.lowercase()}; ${restrictions.size} restriction(s)",
        )
        return Outcome.Applied(restrictions)
    }

    private fun captureBaselines(
        context: Context,
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        policy: ManagedDevicePolicy,
    ) {
        check(
            DeviceOwnerStateLedger.capturePolicyBaseline(context, manager, admin, managedRestrictions) &&
                DeviceOwnerStateLedger.captureNetworkBaselines(context, manager, admin) &&
                DeviceOwnerStateLedger.captureSystemAppBaselines(context) &&
                DeviceOwnerStateLedger.capturePackageBaselines(
                    context,
                    manager,
                    admin,
                    policy.hiddenSystemApps + policy.allowedSystemApps + BuildConfig.APPLICATION_ID,
                ) &&
                DeviceOwnerStateLedger.baselinesReady(
                    DeviceOwnerStateLedger.read(context),
                    requireUserControl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                ),
        ) { "device_owner_baseline_unavailable" }
    }

    private fun applyRestrictions(
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        restrictions: Set<String>,
        baseline: Set<String>,
    ): Boolean {
        managedRestrictions.forEach { restriction ->
            if (restriction in restrictions) {
                manager.addUserRestriction(admin, restriction)
            } else if (restriction !in baseline) {
                manager.clearUserRestriction(admin, restriction)
            }
        }
        return runCatching {
            val actual = manager.getUserRestrictions(admin).keySet()
            restrictions.all { it in actual } && baseline.intersect(managedRestrictions).all { it in actual }
        }.getOrDefault(false)
    }

    private fun applyNetworkPolicy(
        context: Context,
        policy: ManagedDevicePolicy,
    ) {
        if (policy.privateDnsHost != null) {
            check(PrivateDnsManager.apply(context, policy.privateDnsHost)) { "private_dns_apply_failed" }
        } else {
            check(DeviceOwnerNetworkStateRestorer.restorePrivateDns(context).isEmpty()) {
                "private_dns_baseline_restore_failed"
            }
        }
        if (policy.vpnPackage != null) {
            check(
                AlwaysOnVpnCoordinator.apply(
                    context,
                    policy.vpnPackage,
                    policy.vpnLockdown,
                    policy.vpnAllowlist,
                ),
            ) { "vpn_apply_failed" }
        } else {
            check(DeviceOwnerNetworkStateRestorer.restoreVpn(context).isEmpty()) {
                "vpn_baseline_restore_failed"
            }
        }
        if (policy.frpAccountIds.isNotEmpty()) {
            check(FrpPolicyManager.apply(context, policy.frpAccountIds)) { "frp_apply_failed" }
        } else {
            check(DeviceOwnerNetworkStateRestorer.restoreFrp(context).isEmpty()) {
                "frp_baseline_restore_failed"
            }
        }
    }

    private fun applyPermissionGrants(
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        context: Context,
        requiredCategories: Set<String>,
    ): Boolean {
        val permissions =
            buildList {
                if ("notifications" in requiredCategories || "notification_text" in requiredCategories) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                if ("location" in requiredCategories || "location_precise" in requiredCategories) {
                    add(Manifest.permission.ACCESS_COARSE_LOCATION)
                    if ("location_precise" in requiredCategories) add(Manifest.permission.ACCESS_FINE_LOCATION)
                }
            }
        var allGranted = true
        permissions.forEach { permission ->
            val result =
                runCatching {
                    manager.setPermissionGrantState(
                        admin,
                        context.packageName,
                        permission,
                        DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                    )
                }.getOrDefault(false)
            allGranted = allGranted && result
            CaptureLog.forContext(context).record(
                "DO_PERMISSION_GRANT_RESULT",
                "$permission: ${if (result) "granted" else "not granted; explicit setup may be required"}",
            )
        }
        return allGranted
    }

    private fun emergencyPackages(context: Context): Set<String> =
        emergencyIntentActions()
            .flatMap { action ->
                runCatching {
                    context.packageManager
                        .queryIntentActivities(Intent(action), PackageManager.MATCH_DEFAULT_ONLY)
                        .mapNotNull { it.activityInfo?.packageName }
                }.getOrDefault(emptyList())
            }.toSet()

    internal fun emergencyIntentActions(): Set<String> =
        setOf(
            Intent.ACTION_DIAL,
            "android.intent.action.CALL_EMERGENCY",
        )
}
