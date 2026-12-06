package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build

/** What offboarding does with one captured baseline, given what the platform says about it. */
internal enum class BaselineRestore {
    /** The phone no longer has this package: there is nothing to restore, and nothing to fail. */
    SKIP,
    RESTORE,

    /** The platform would not say whether it has the package, so the owner stays in place. */
    FAIL,
}

internal fun baselineRestoreAction(installed: PackageInstallState): BaselineRestore =
    when (installed) {
        PackageInstallState.NOT_INSTALLED -> BaselineRestore.SKIP
        PackageInstallState.INSTALLED -> BaselineRestore.RESTORE
        PackageInstallState.UNREADABLE -> BaselineRestore.FAIL
    }

/** Restores only state captured before Phone Diary applied a managed-device policy. */
object DeviceOwnerStateRestorer {
    internal fun suspensionStateMatches(
        expected: Boolean,
        actual: Boolean,
    ): Boolean = expected == actual

    fun restore(context: Context): List<String> = restorePackages(context) + restoreRestrictions(context)

    fun restorePackages(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.packageBaselinesCaptured) return listOf("package_baseline_unavailable")
        val errors = mutableListOf<String>()

        state.packageBaselines.forEach { baseline ->
            when (baselineRestoreAction(InstalledPackage.state(context.packageManager, baseline.packageName))) {
                // Offboarding must never replay a suspension for a package the phone no longer
                // has: the write is refused, the read-back can never match, and the mismatch
                // would keep the Device Owner in place forever.
                BaselineRestore.SKIP -> Unit
                BaselineRestore.FAIL -> errors += "restore_installed:${baseline.packageName}"
                BaselineRestore.RESTORE -> errors += restorePackageBaseline(context, manager, admin, baseline)
            }
        }

        if (state.userControlCaptured && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                manager.setUserControlDisabledPackages(
                    admin,
                    state.baselineUserControlDisabledPackages.toList(),
                )
                check(
                    manager
                        .getUserControlDisabledPackages(admin)
                        .toSet() == state.baselineUserControlDisabledPackages,
                )
            }.onFailure { errors += "restore_user_control" }
        }
        return errors
    }

    /** Restores one captured package baseline and proves each control read back as captured. */
    private fun restorePackageBaseline(
        context: Context,
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        baseline: DeviceOwnerPackageBaseline,
    ): List<String> {
        val errors = mutableListOf<String>()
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
        runCatching {
            check(manager.isApplicationHidden(admin, baseline.packageName) == baseline.hidden)
        }.onFailure { errors += "restore_hidden_readback:${baseline.packageName}" }
        runCatching {
            check(manager.isUninstallBlocked(admin, baseline.packageName) == baseline.uninstallBlocked)
        }.onFailure { errors += "restore_uninstall_readback:${baseline.packageName}" }
        runCatching {
            check(
                suspensionStateMatches(
                    expected = baseline.suspended,
                    actual = context.packageManager.isPackageSuspended(baseline.packageName),
                ),
            )
        }.onFailure { errors += "restore_suspended_readback:${baseline.packageName}" }
        return errors
    }

    fun restoreRestrictions(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val manager =
            context.getSystemService(DevicePolicyManager::class.java)
                ?: return listOf("device_policy_unavailable")
        val admin = PhoneDiaryAdmin.component(context)
        val state = DeviceOwnerStateLedger.read(context)
        if (!state.restrictionsCaptured) return listOf("restriction_baseline_unavailable")
        val current =
            runCatching { manager.getUserRestrictions(admin).keySet() }
                .getOrElse { return listOf("read_restrictions") }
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
        runCatching {
            val actual = manager.getUserRestrictions(admin).keySet()
            check(actual.intersect(state.managedRestrictions) == state.baselineRestrictions)
        }.onFailure { errors += "restriction_readback" }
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
        if (!state.autoTimeCaptured) errors += "auto_time_baseline_unavailable"
        if (!state.autoTimeZoneCaptured) errors += "auto_time_zone_baseline_unavailable"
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
        if (!state.lockTaskCaptured || !state.lockTaskFeaturesCaptured) return false
        return runCatching {
            val admin = PhoneDiaryAdmin.component(context)
            manager.setLockTaskPackages(admin, state.baselineLockTaskPackages.toTypedArray())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                manager.setLockTaskFeatures(admin, state.baselineLockTaskFeatures)
                check(manager.getLockTaskFeatures(admin) == state.baselineLockTaskFeatures)
            }
            check(manager.getLockTaskPackages(admin).toSet() == state.baselineLockTaskPackages)
            true
        }.getOrDefault(false)
    }
}
