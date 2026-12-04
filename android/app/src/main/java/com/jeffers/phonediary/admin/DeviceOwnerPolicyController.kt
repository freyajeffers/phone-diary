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
        applyRestrictions(manager, admin, restrictions, baselineRestrictions)
        manager.setAffiliationIds(admin, setOf(DeviceOwnerDecision.AFFILIATION_ID))
        manager.setUninstallBlocked(admin, BuildConfig.APPLICATION_ID, true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.setUserControlDisabledPackages(
                admin,
                DeviceOwnerDecision.userControlDisabledPackages(BuildConfig.APPLICATION_ID).toList(),
            )
        }
        manager.setAutoTimeEnabled(admin, true)
        manager.setAutoTimeZoneEnabled(admin, true)
        applyPermissionGrants(manager, admin, context, requiredCategories)
        if (policy.restoreSystemApps) SystemAppController.restoreStrippedSystemApps(context)
        SystemAppController.enableConfiguredSystemApps(context, policy.allowedSystemApps)
        SystemAppController.applyHiddenPackages(context, policy.hiddenSystemApps)
        if (policy.focusLockTask) {
            DeviceOwnerFocusController.apply(context, policy.focusPackages, emergencyPackages(context))
        } else {
            DeviceOwnerFocusController.clear(context)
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
        DeviceOwnerStateLedger.capturePolicyBaseline(context, manager, admin, managedRestrictions)
        DeviceOwnerStateLedger.captureNetworkBaselines(context, manager, admin)
        DeviceOwnerStateLedger.captureSystemAppBaselines(context)
        DeviceOwnerStateLedger.capturePackageBaselines(
            context,
            manager,
            admin,
            policy.hiddenSystemApps + policy.allowedSystemApps + BuildConfig.APPLICATION_ID,
        )
    }

    private fun applyRestrictions(
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        restrictions: Set<String>,
        baseline: Set<String>,
    ) {
        managedRestrictions.forEach { restriction ->
            if (restriction in restrictions) {
                manager.addUserRestriction(admin, restriction)
            } else if (restriction !in baseline) {
                manager.clearUserRestriction(admin, restriction)
            }
        }
    }

    private fun applyNetworkPolicy(
        context: Context,
        policy: ManagedDevicePolicy,
    ) {
        if (policy.privateDnsHost != null) {
            val baseline = DeviceOwnerStateQueries.baselinePrivateDns(context)
            check(baseline != null) { "private_dns_baseline_unavailable" }
            check(PrivateDnsManager.apply(context, policy.privateDnsHost)) { "private_dns_apply_failed" }
        } else {
            check(PrivateDnsManager.apply(context, null)) { "private_dns_clear_failed" }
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
            check(AlwaysOnVpnCoordinator.apply(context, null, false, emptySet())) { "vpn_clear_failed" }
        }
        if (policy.frpAccountIds.isNotEmpty()) {
            check(FrpPolicyManager.apply(context, policy.frpAccountIds)) { "frp_apply_failed" }
        } else {
            check(FrpPolicyManager.apply(context, emptyList())) { "frp_clear_failed" }
        }
    }

    private fun applyPermissionGrants(
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        context: Context,
        requiredCategories: Set<String>,
    ) {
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
            CaptureLog.forContext(context).record(
                "DO_PERMISSION_GRANT_RESULT",
                "$permission: ${if (result) "granted" else "not granted; explicit setup may be required"}",
            )
        }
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
