package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.inputmethod.InputMethodManager
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.Allowance
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.DeviceOwnerRuntimePolicy
import com.jeffers.phonediary.guard.PauseScope
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.guard.UsageLedger

/** Best-effort restoration of system packages stripped by QR provisioning. */
object SystemAppController {
    private val baselineUtilityIntents =
        listOf(
            Intent(Intent.ACTION_DIAL),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING),
            Intent("android.media.action.STILL_IMAGE_CAMERA"),
            Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CONTACTS),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR),
        )

    fun restoreStrippedSystemApps(context: Context): Int = DeviceOwnerSystemAppRestorer.restoreSystemApps(context)

    /** Re-enables baseline utility apps when QR provisioning stripped system packages. */
    fun restoreBaselineUtilityApps(context: Context): Int {
        if (!DeviceOwnerGuard.isOwner(context)) return 0
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return 0
        val admin = PhoneDiaryAdmin.component(context)
        var enabled = 0
        baselineUtilityIntents.forEach { intent ->
            runCatching {
                enabled += manager.enableSystemApp(admin, intent)
            }
        }
        if (enabled > 0) {
            CaptureLog.forContext(context).record(
                "DO_SYSTEM_APPS_RESTORED",
                "$enabled baseline utility app(s) enabled",
            )
        }
        return enabled
    }

    /** Re-enables explicitly configured system packages and verifies their effective state. */
    fun enableConfiguredSystemApps(
        context: Context,
        packages: Set<String>,
    ): Int {
        if (!DeviceOwnerGuard.isOwner(context)) return 0
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return 0
        val admin = PhoneDiaryAdmin.component(context)
        val targets = SystemAppPolicy.enableTargets(packages, BuildConfig.APPLICATION_ID)
        val enabled =
            targets.count { packageName ->
                runCatching {
                    manager.enableSystemApp(admin, packageName)
                    context.packageManager
                        .getApplicationInfo(packageName, PackageManager.MATCH_DISABLED_COMPONENTS)
                        .enabled
                }.getOrDefault(false)
            }
        if (enabled > 0) {
            CaptureLog.forContext(context).record(
                "DO_CONFIGURED_SYSTEM_APPS_ENABLED",
                "$enabled configured system app(s) enabled",
            )
        }
        return enabled
    }

    fun applyHiddenPackages(
        context: Context,
        packages: Set<String>,
    ): Int {
        if (!DeviceOwnerGuard.isOwner(context)) return 0
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return 0
        val admin = PhoneDiaryAdmin.component(context)
        val targets = packages.filter { it != BuildConfig.APPLICATION_ID }.toSet()
        val before = DeviceOwnerStateLedger.read(context).packageBaselines.associateBy { it.packageName }
        DeviceOwnerStateLedger.capturePackageBaselines(context, manager, admin, targets)
        var changed = 0
        before.values
            .filter { it.packageName != BuildConfig.APPLICATION_ID && it.packageName !in targets }
            .forEach { baseline ->
                runCatching {
                    if (manager.setApplicationHidden(admin, baseline.packageName, baseline.hidden)) changed++
                }
            }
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
                manager.setPackagesSuspended(
                    PhoneDiaryAdmin.component(context),
                    targets.toTypedArray(),
                    true,
                )
            }.getOrDefault(emptyArray())
        val applied = targets - unsuspended.toSet()
        if (applied.isNotEmpty()) {
            CaptureLog.forContext(context).record("DO_PACKAGES_SUSPENDED", "$reason: ${applied.size} app(s)")
        }
        return applied
    }

    fun clearSuspensions(context: Context): Int {
        if (!DeviceOwnerGuard.isOwner(context)) return 0
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return 0
        val admin = PhoneDiaryAdmin.component(context)
        var restored = 0
        DeviceOwnerStateLedger.read(context).packageBaselines.forEach { baseline ->
            runCatching {
                manager.setPackagesSuspended(admin, arrayOf(baseline.packageName), baseline.suspended)
                restored++
            }
        }
        if (restored > 0) {
            CaptureLog.forContext(context).record(
                "DO_PACKAGES_RESTORED",
                "$restored package suspension state(s) reconciled",
            )
        }
        return restored
    }

    /** True when native suspension is active for this owner and lifecycle state. */
    fun isNativeEnforcement(context: Context): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val managed =
            PolicyStore(context)
                .load()
                ?.let { ManagedDevicePolicy.fromBody(it.body) }
                ?: return false
        return DeviceOwnerRuntimePolicy.enforcement(
            isOwner = true,
            phase1Verified = DeviceOwnerFeatureGate.isPhase1Verified(context),
            mode = managed.enforcementMode,
            blocked = true,
        ) == DeviceOwnerRuntimePolicy.Enforcement.NATIVE_SUSPEND
    }

    /** Re-applies the signed local policy after unlock/boot, without network dependence. */
    fun reconcile(context: Context): Set<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return emptySet()
        val store =
            com.jeffers.phonediary.data
                .PolicyStore(context)
        val managed =
            store
                .load()
                ?.let {
                    com.jeffers.phonediary.data.ManagedDevicePolicy
                        .fromBody(it.body)
                }
                ?: ManagedDevicePolicy()
        val native =
            DeviceOwnerRuntimePolicy.enforcement(
                isOwner = true,
                phase1Verified = DeviceOwnerFeatureGate.isPhase1Verified(context),
                mode = managed.enforcementMode,
                blocked = true,
            ) == DeviceOwnerRuntimePolicy.Enforcement.NATIVE_SUSPEND
        if (!native) {
            clearSuspensions(context)
            return emptySet()
        }

        clearSuspensions(context)
        val exemptions = resolveExemptions(context)
        val bedtimeActive =
            managed.bedtime?.let { window ->
                DeviceOwnerRuntimePolicy.isWindowActive(
                    java.time.ZonedDateTime.now(),
                    window,
                )
            } == true
        val candidates =
            (
                store.managedPackages() +
                    if (store.pauseScope() == PauseScope.ALL) installedUserPackages(context) else emptySet()
            ) -
                exemptions.all
        val pauseStore = PauseStore(context)
        val usage = UsageLedger(context)
        val bonuses = BonusStore(context)
        val targets =
            candidates.filterTo(linkedSetOf()) { packageName ->
                val paused =
                    pauseStore.isPaused() &&
                        PauseScope.shouldBlock(packageName, store.pauseScope(), store.managedPackages(), exemptions.all)
                val limit = store.rules()[packageName]
                val overBudget =
                    limit != null &&
                        Allowance.effectiveBudgetSeconds(
                            limitSeconds = limit,
                            bonusMinutes = bonuses.bonusToday(packageName),
                            floorSeconds = bonuses.floorToday(packageName),
                        ) <= usage.secondsToday(packageName)
                paused || bedtimeActive || overBudget
            }
        return suspend(
            context = context,
            candidates = targets,
            launcherPackage = exemptions.launcher,
            dialerPackage = exemptions.dialer,
            imePackages = exemptions.ime,
            emergencyPackages = exemptions.emergency,
            reason = if (bedtimeActive) "Bedtime is active" else "local policy reconciliation",
        )
    }

    fun reapplyIfNeeded(
        context: Context,
        packageName: String,
    ): Set<String> {
        if (!isNativeEnforcement(context)) return emptySet()
        val store = PolicyStore(context)
        val managed = store.load()?.let { ManagedDevicePolicy.fromBody(it.body) } ?: return emptySet()
        val exemptions = resolveExemptions(context)
        if (packageName in exemptions.all) return emptySet()
        val paused =
            PauseStore(context).isPaused() &&
                PauseScope.shouldBlock(packageName, store.pauseScope(), store.managedPackages(), exemptions.all)
        val bedtimeActive =
            managed.bedtime?.let { window ->
                DeviceOwnerRuntimePolicy.isWindowActive(java.time.ZonedDateTime.now(), window)
            } == true
        val limit = store.rules()[packageName]
        if (limit == null && !paused && !bedtimeActive) return emptySet()
        val bonuses = BonusStore(context)
        val budget =
            limit?.let {
                Allowance.effectiveBudgetSeconds(
                    limitSeconds = it,
                    bonusMinutes = bonuses.bonusToday(packageName),
                    floorSeconds = bonuses.floorToday(packageName),
                )
            }
        val overBudget = budget != null && UsageLedger(context).secondsToday(packageName) >= budget
        if (DeviceOwnerRuntimePolicy.shouldClearNativeSuspension(paused, bedtimeActive, overBudget)) {
            unsuspend(context, setOf(packageName))
            return emptySet()
        }
        return suspend(
            context = context,
            candidates = setOf(packageName),
            launcherPackage = exemptions.launcher,
            dialerPackage = exemptions.dialer,
            imePackages = exemptions.ime,
            emergencyPackages = exemptions.emergency,
            reason =
                when {
                    bedtimeActive -> "Bedtime is active"
                    paused -> "A parent has paused this app"
                    else -> "Daily app limit reached"
                },
        )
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

    private data class Exemptions(
        val all: Set<String>,
        val launcher: String?,
        val dialer: String?,
        val ime: Set<String>,
        val emergency: Set<String>,
    )

    private fun resolveExemptions(context: Context): Exemptions {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val launcher =
            runCatching {
                context.packageManager
                    .resolveActivity(homeIntent, 0)
                    ?.activityInfo
                    ?.packageName
            }.getOrNull()
        val dialer =
            runCatching {
                context.packageManager
                    .resolveActivity(Intent(Intent.ACTION_DIAL), 0)
                    ?.activityInfo
                    ?.packageName
            }.getOrNull()
        val emergency =
            runCatching {
                context.packageManager
                    .queryIntentActivities(Intent("android.intent.action.CALL_EMERGENCY"), 0)
                    .mapNotNull { it.activityInfo?.packageName }
                    .toSet()
            }.getOrDefault(emptySet()) + PauseScope.EMERGENCY_PACKAGES
        val ime =
            runCatching {
                context
                    .getSystemService(InputMethodManager::class.java)
                    .enabledInputMethodList
                    .map { it.packageName }
                    .toSet()
            }.getOrDefault(emptySet())
        return Exemptions(
            all = setOfNotNull(BuildConfig.APPLICATION_ID, "com.android.systemui", launcher, dialer) + ime + emergency,
            launcher = launcher,
            dialer = dialer,
            ime = ime,
            emergency = emergency,
        )
    }

    private fun installedUserPackages(context: Context): Set<String> =
        runCatching {
            context.packageManager
                .getInstalledApplications(0)
                .filter { info ->
                    info.packageName != BuildConfig.APPLICATION_ID &&
                        (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
                }.map { it.packageName }
                .toSet()
        }.getOrDefault(emptySet())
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
