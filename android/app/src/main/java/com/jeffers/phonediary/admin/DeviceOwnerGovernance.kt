package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.CaptureLog

/** Best-effort restoration of system packages stripped by QR provisioning. */
object SystemAppController {
    fun restoreStrippedSystemApps(context: Context): Int = DeviceOwnerStateRestorer.restoreSystemApps(context)

    fun applyHiddenPackages(
        context: Context,
        packages: Set<String>,
    ): Int {
        if (!DeviceOwnerGuard.isOwner(context)) return 0
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return 0
        val admin = PhoneDiaryAdmin.component(context)
        val targets = packages.filter { it != BuildConfig.APPLICATION_ID }.toSet()
        DeviceOwnerStateLedger.capturePackageBaselines(context, manager, admin, targets)
        var changed = 0
        targets.forEach { packageName ->
            runCatching {
                if (manager.setApplicationHidden(admin, packageName, true)) changed++
            }
        }
        return changed
    }

    fun clearPackageVisibility(context: Context) {
        if (!DeviceOwnerGuard.isOwner(context)) return
        DeviceOwnerStateRestorer.restore(context)
    }
}

/** Native OS-level pause control. It never targets emergency or recovery packages. */
object DeviceOwnerPackageController {
    fun suspend(
        context: Context,
        candidates: Set<String>,
        launcherPackage: String?,
        dialerPackage: String?,
        imePackages: Set<String>,
        emergencyPackages: Set<String>,
        reason: String,
    ): Set<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return emptySet()
        val targets =
            com.jeffers.phonediary.guard.PackageSuspensionController.safeTargets(
                candidates,
                BuildConfig.APPLICATION_ID,
                launcherPackage,
                dialerPackage,
                imePackages,
                emergencyPackages,
            )
        if (targets.isEmpty()) return emptySet()
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return emptySet()
        DeviceOwnerStateLedger.capturePackageBaselines(
            context,
            manager,
            PhoneDiaryAdmin.component(context),
            targets,
        )
        val unsuspended =
            runCatching {
                manager.setPackagesSuspended(PhoneDiaryAdmin.component(context), targets.toTypedArray(), true)
            }.getOrDefault(emptyArray())
        val applied = targets - unsuspended.toSet()
        if (applied.isNotEmpty()) {
            CaptureLog.forContext(context).record("DO_PACKAGES_SUSPENDED", "$reason: ${applied.size} app(s)")
        }
        return applied
    }

    fun unsuspend(
        context: Context,
        packages: Set<String>,
    ) {
        if (!DeviceOwnerGuard.isOwner(context) || packages.isEmpty()) return
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = PhoneDiaryAdmin.component(context)
        packages.forEach { packageName ->
            val baseline =
                DeviceOwnerStateLedger
                    .read(context)
                    .packageBaselines
                    .firstOrNull { it.packageName == packageName }
            runCatching {
                manager.setPackagesSuspended(admin, arrayOf(packageName), baseline?.suspended ?: false)
            }
        }
        CaptureLog.forContext(context).record("DO_PACKAGES_UNSUSPENDED", "${packages.size} app(s) are available again")
    }
}

object DeviceOwnerFocusController {
    fun apply(
        context: Context,
        requested: Set<String>,
        emergencyPackages: Set<String>,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val packages =
            com.jeffers.phonediary.guard.FocusModeController.safeAllowlist(
                requested,
                BuildConfig.APPLICATION_ID,
                emergencyPackages,
            )
        manager.setLockTaskPackages(PhoneDiaryAdmin.component(context), packages.toTypedArray())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager.setLockTaskFeatures(
                PhoneDiaryAdmin.component(context),
                DevicePolicyManager.LOCK_TASK_FEATURE_HOME or
                    DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW or
                    DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS or
                    DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS,
            )
        }
        CaptureLog.forContext(context).record(
            "DO_FOCUS_POLICY_APPLIED",
            "Focus mode allowlist has ${packages.size} app(s)",
        )
        return true
    }

    fun clear(context: Context) {
        if (!DeviceOwnerGuard.isOwner(context)) return
        DeviceOwnerStateRestorer.restoreLockTaskPackages(context)
    }
}
