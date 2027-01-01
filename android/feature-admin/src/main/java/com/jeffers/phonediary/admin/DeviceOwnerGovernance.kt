package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.inputmethod.InputMethodManager
import com.jeffers.phonediary.data.AppCategoryResolver
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.EmergencySafetyFloor
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.OverrideStore
import com.jeffers.phonediary.data.PauseScope
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.Allowance
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.DayPlan
import com.jeffers.phonediary.guard.DeviceOwnerRuntimePolicy
import com.jeffers.phonediary.guard.DialerPackages
import com.jeffers.phonediary.guard.LauncherPackages
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.guard.ProfileState
import com.jeffers.phonediary.guard.UsageLedger

/** Best-effort restoration of system packages stripped by QR provisioning. */
object SystemAppController {
    fun restoreStrippedSystemApps(context: Context): Int = DeviceOwnerSystemAppRestorer.restoreSystemApps(context)

    fun restoreStrippedSystemAppsResult(context: Context): DeviceOwnerSystemAppRestorer.Result =
        DeviceOwnerSystemAppRestorer.restoreSystemAppsResult(context)

    /** Re-enables explicitly configured system packages and verifies their effective state. */
    fun enableConfiguredSystemApps(
        context: Context,
        packages: Set<String>,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val targets = SystemAppPolicy.enableTargets(packages, context.packageName)
        val failed =
            targets.any { packageName ->
                runCatching {
                    manager.enableSystemApp(admin, packageName)
                    context.packageManager
                        .getApplicationInfo(packageName, PackageManager.MATCH_DISABLED_COMPONENTS)
                        .enabled
                }.getOrDefault(false).not()
            }
        if (!failed && targets.isNotEmpty()) {
            CaptureLog.forContext(context).record(
                "DO_CONFIGURED_SYSTEM_APPS_ENABLED",
                "${targets.size} configured system app(s) enabled",
            )
        }
        return !failed
    }

    /**
     * Hides the packages a parent named — except the ones this phone must never lose.
     *
     * The filter used to keep only this app out, so a signed policy could hide the dialer,
     * the in-call screen, the messaging app behind 988 and the lock-screen emergency dialer
     * (R10-ADV8-01). [EmergencySafetyFloor] is asked first and its refusals are recorded, so
     * a parent who tries sees that the phone declined rather than a silently ignored rule.
     */
    fun applyHiddenPackages(
        context: Context,
        packages: Set<String>,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        // The fixed floor covers AOSP/OEM fallbacks; the resolved floor covers an OEM package
        // name that is not in that list. Resolution is additive and may never shrink the floor.
        val resolvedUnblockable =
            DialerPackages.resolve(context) +
                setOfNotNull(LauncherPackages.resolve(context.packageManager))
        val unblockablePackages = EmergencySafetyFloor.unblockablePackages(resolvedUnblockable)
        val refused = EmergencySafetyFloor.refused(packages, unblockablePackages)
        if (refused.isNotEmpty()) {
            CaptureLog.forContext(context).record(
                "SAFETY_FLOOR_REFUSED",
                "${refused.size} emergency package(s) were not hidden",
            )
        }
        val targets =
            EmergencySafetyFloor
                .permitted(packages, unblockablePackages)
                .filter { it != context.packageName }
                .toSet()
        val before = DeviceOwnerStateLedger.read(context).packageBaselines.associateBy { it.packageName }
        if (!DeviceOwnerStateLedger.capturePackageBaselines(context, manager, admin, targets)) return false
        var failed = false
        before.values
            .filter { it.packageName != context.packageName && it.packageName !in targets }
            .forEach { baseline ->
                runCatching { manager.setApplicationHidden(admin, baseline.packageName, baseline.hidden) }
                    .onFailure { failed = true }
            }
        targets.forEach { packageName ->
            runCatching { manager.setApplicationHidden(admin, packageName, true) }
                .onFailure { failed = true }
        }
        val readBack =
            before.values
                .filter { it.packageName != context.packageName && it.packageName !in targets }
                .all { baseline ->
                    runCatching {
                        manager.isApplicationHidden(admin, baseline.packageName) == baseline.hidden
                    }.getOrDefault(false)
                } &&
                targets.all { packageName ->
                    runCatching { manager.isApplicationHidden(admin, packageName) }.getOrDefault(false)
                }
        return !failed && readBack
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
        dialerPackages: Set<String>,
        imePackages: Set<String>,
        emergencyPackages: Set<String>,
        reason: String,
    ): Set<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return emptySet()
        // `safeTargets` already excludes what this device resolved as its dialer, launcher and
        // keyboards. The floor is subtracted again here so a resolution that came back thin
        // cannot suspend an emergency package (R10-ADV8-01).
        val targets =
            com.jeffers.phonediary.guard.PackageSuspensionController.safeTargets(
                candidates,
                context.packageName,
                launcherPackage,
                dialerPackages,
                imePackages,
                emergencyPackages,
            ) - EmergencySafetyFloor.unblockablePackages(emergencyPackages)
        if (targets.isEmpty()) return emptySet()
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return emptySet()
        val admin = PhoneDiaryAdmin.component(context)
        // A suspension the ledger does not know about can never be lifted: the release path
        // walks the ledger, so an unrecorded suspension is an app stuck closed until the phone
        // is unenrolled. Capture first, then suspend only what was actually recorded.
        runCatching { DeviceOwnerStateLedger.capturePackageBaselines(context, manager, admin, targets) }
        val recorded =
            DeviceOwnerStateLedger
                .read(context)
                .packageBaselines
                .map { it.packageName }
                .toSet()
        val suspendable = targets.filterTo(linkedSetOf()) { it in recorded }
        val unrecorded = targets - suspendable
        if (unrecorded.isNotEmpty()) {
            CaptureLog.forContext(context).record(
                "DO_PACKAGES_NOT_RECORDED",
                "$reason: ${unrecorded.size} app(s) left as they were, the phone could not record them",
            )
        }
        if (suspendable.isEmpty()) return emptySet()
        val unsuspended =
            runCatching {
                manager.setPackagesSuspended(
                    admin,
                    suspendable.toTypedArray(),
                    true,
                )
            }.getOrDefault(emptyArray())
        val applied = suspendable - unsuspended.toSet()
        if (applied.isNotEmpty()) {
            CaptureLog.forContext(context).record("DO_PACKAGES_SUSPENDED", "$reason: ${applied.size} app(s)")
        }
        return applied
    }

    /**
     * Puts every recorded package back to the state it was found in, touching only what differs.
     *
     * The ledger holds the pre-adoption state, so a package already at its baseline is left
     * alone: re-applying it was hundreds of no-op platform calls per pass, and a call that
     * fails on a no-op turns a correct phone into a failed one.
     */
    fun clearSuspensions(context: Context): Int {
        if (!DeviceOwnerGuard.isOwner(context)) return 0
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return 0
        val admin = PhoneDiaryAdmin.component(context)
        var restored = 0
        DeviceOwnerStateLedger.read(context).packageBaselines.forEach { baseline ->
            val current =
                PackageSuspension.readState(baseline.packageName) {
                    manager.isPackageSuspended(admin, baseline.packageName)
                }
            if (current == null || current == baseline.suspended) return@forEach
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
                mode = managed.enforcementMode,
                blocked = true,
            ) == DeviceOwnerRuntimePolicy.Enforcement.NATIVE_SUSPEND
        if (!native) {
            clearSuspensions(context)
            return emptySet()
        }

        val exemptions = resolveExemptions(context)
        val now = java.time.ZonedDateTime.now()
        val profileState = ProfileState(context)
        val plan = DayPlan.resolve(now, managed, profileState.placeIn(managed), profileState.override(now.toLocalDate()))
        val bedtimeActive = DayPlan.bedtimeEndMillis(now, managed, plan) != null
        val focusActive = DayPlan.focusEndMillis(now, managed, plan) != null
        val usage = UsageLedger(context)
        val allUsage = usage.allSecondsToday().filterKeys { it !in exemptions.all }
        val dailyCap = store.dailyCapSeconds()
        val overDailyCap = dailyCap != null && allUsage.values.sum() >= dailyCap
        val categoryBudgets = store.categoryBudgets()
        val overCategories =
            categoryBudgets
                .filter { (category, budget) ->
                    allUsage
                        .filterKeys { AppCategoryResolver.resolve(context, it) == category }
                        .values
                        .sum() >= budget
                }.keys
        val includeAllPausable =
            store.pauseScope() == PauseScope.ALL ||
                bedtimeActive ||
                focusActive ||
                overDailyCap ||
                overCategories.isNotEmpty()
        val candidates =
            (
                store.managedPackages() +
                    if (includeAllPausable) pausablePackages(context, exemptions) else emptySet()
            ) -
                exemptions.all
        val pauseStore = PauseStore(context)
        val bonuses = BonusStore(context)
        val overrides = OverrideStore(context)
        val rules = store.rules()
        val targets =
            candidates.filterTo(linkedSetOf()) { packageName ->
                val paused =
                    pauseStore.isPaused() &&
                        PauseScope.shouldBlock(
                            packageName,
                            store.pauseScope(),
                            store.managedPackages(),
                            exemptions.all,
                            exemptions.dialers,
                        )
                val blockedByFocus = focusActive && packageName !in plan.focusPackages
                val overrideActive = overrides.active(packageName)
                val blockedByDailyCap = overDailyCap && !overrideActive
                val blockedByCategory =
                    overCategories.isNotEmpty() &&
                        AppCategoryResolver.resolve(context, packageName) in overCategories &&
                        !overrideActive
                val limit = rules[packageName]
                // A time-boxed override releases budget limits, not bedtime, focus, or a pause:
                // a window that undercut those would be a way around a phone the family has
                // put down.
                val overBudget =
                    limit != null &&
                        Allowance.effectiveBudgetSeconds(
                            limitSeconds = limit,
                            bonusMinutes = bonuses.bonusToday(packageName),
                            floorSeconds = bonuses.floorToday(packageName),
                        ) <= usage.secondsToday(packageName) &&
                        !overrideActive
                paused || bedtimeActive || blockedByFocus || blockedByDailyCap || blockedByCategory || overBudget
            }
        val reason =
            when {
                bedtimeActive -> "Bedtime is active"
                focusActive -> "Focus routine is active"
                overDailyCap -> "Daily screen-time cap reached"
                overCategories.isNotEmpty() -> "Category limit reached"
                else -> "local policy reconciliation"
            }
        return applyDesired(
            context = context,
            desired = targets,
            exemptions = exemptions,
            reason = reason,
        )
    }

    /**
     * Makes the platform's suspension set match [desired], touching only what differs.
     *
     * The clear-then-apply shape that used to live here unsuspended every blocked app and
     * re-suspended it in the next statement, which is a window a child can launch an app in —
     * and it asked the platform to redo hundreds of correct suspensions on every watchdog tick
     * (R12-A1-04).
     *
     * The difference is computed against what the platform reports *now*, not against the
     * ledger and not against what the last pass wrote: a suspension the platform lost (an
     * update, a child with developer options, an OEM service) is in neither the ledger nor the
     * last pass's set, so a diff that trusted local bookkeeping would never re-apply it.
     *
     * When the platform will not say what it holds, the only safe direction is to add: a
     * package this pass cannot see stays suspended until a later pass can read it, because
     * releasing something that was blocked is the failure that matters.
     *
     * @return the packages newly suspended by this pass.
     */
    private fun applyDesired(
        context: Context,
        desired: Set<String>,
        exemptions: Exemptions,
        reason: String,
    ): Set<String> {
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return emptySet()
        val admin = PhoneDiaryAdmin.component(context)
        val ledger = DeviceOwnerStateLedger.read(context).packageBaselines
        // A package that was already suspended before Phone Diary adopted this phone is put
        // back the way it was found, not released: the baseline is somebody else's decision.
        val ours = ledger.filterNot { it.suspended }.map { it.packageName }.toSet()
        // Only packages this phone has ever touched (plus the desired set) are read back: the
        // inventory of a retail handset is hundreds of packages, and none of the others can be
        // in our suspension set.
        val known = desired + ours
        val applied =
            PackageSuspension.readApplied(
                packages = known,
                isSuspended = { packageName -> manager.isPackageSuspended(admin, packageName) },
            )
        val delta =
            PackageSuspension.plan(
                desired = desired,
                current = applied.suspended,
                protected = exemptions.all + applied.unreadable,
            )
        release(context, delta.release)
        if (delta.suspend.isEmpty()) return emptySet()
        return suspend(
            context = context,
            candidates = delta.suspend,
            launcherPackage = exemptions.launcher,
            dialerPackages = exemptions.dialers,
            imePackages = exemptions.ime,
            emergencyPackages = exemptions.emergency,
            reason = reason,
        )
    }

    /** Lifts suspension from exactly these packages, and nothing else. */
    private fun release(
        context: Context,
        packages: Set<String>,
    ): Int {
        if (packages.isEmpty()) return 0
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return 0
        val admin = PhoneDiaryAdmin.component(context)
        var released = 0
        packages.forEach { packageName ->
            runCatching {
                val result = manager.setPackagesSuspended(admin, arrayOf(packageName), false)
                if (result.isEmpty()) released += 1
            }
        }
        if (released > 0) {
            CaptureLog.forContext(context).record(
                "DO_PACKAGES_RELEASED",
                "$released app(s) are no longer paused",
            )
        }
        return released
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
                PauseScope.shouldBlock(
                    packageName,
                    store.pauseScope(),
                    store.managedPackages(),
                    exemptions.all,
                    exemptions.dialers,
                )
        val now = java.time.ZonedDateTime.now()
        val profileState = ProfileState(context)
        val plan = DayPlan.resolve(now, managed, profileState.placeIn(managed), profileState.override(now.toLocalDate()))
        val bedtimeActive = DayPlan.bedtimeEndMillis(now, managed, plan) != null
        val blockedByFocus =
            DayPlan.focusEndMillis(now, managed, plan) != null && packageName !in plan.focusPackages
        val usage = UsageLedger(context)
        val allUsage = usage.allSecondsToday().filterKeys { it !in exemptions.all }
        val overrideActive = OverrideStore(context).active(packageName)
        val dailyCap = store.dailyCapSeconds()
        val blockedByDailyCap = dailyCap != null && allUsage.values.sum() >= dailyCap && !overrideActive
        val categoryBudgets = store.categoryBudgets()
        val pkgCategory = AppCategoryResolver.resolve(context, packageName)
        val categoryBudget = categoryBudgets[pkgCategory]
        val blockedByCategory =
            categoryBudget != null &&
                allUsage
                    .filterKeys { AppCategoryResolver.resolve(context, it) == pkgCategory }
                    .values
                    .sum() >= categoryBudget &&
                !overrideActive
        val limit = store.rules()[packageName]
        if (limit == null &&
            !paused &&
            !bedtimeActive &&
            !blockedByFocus &&
            !blockedByDailyCap &&
            !blockedByCategory
        ) {
            return emptySet()
        }
        val bonuses = BonusStore(context)
        val budget =
            limit?.let {
                Allowance.effectiveBudgetSeconds(
                    limitSeconds = it,
                    bonusMinutes = bonuses.bonusToday(packageName),
                    floorSeconds = bonuses.floorToday(packageName),
                )
            }
        val overBudget =
            budget != null &&
                usage.secondsToday(packageName) >= budget &&
                !overrideActive
        if (DeviceOwnerRuntimePolicy.shouldClearNativeSuspension(
                paused = paused,
                bedtimeActive = bedtimeActive || blockedByFocus,
                overBudget = overBudget || blockedByDailyCap || blockedByCategory,
            )
        ) {
            unsuspend(context, setOf(packageName))
            return emptySet()
        }
        return suspend(
            context = context,
            candidates = setOf(packageName),
            launcherPackage = exemptions.launcher,
            dialerPackages = exemptions.dialers,
            imePackages = exemptions.ime,
            emergencyPackages = exemptions.emergency,
            reason =
                when {
                    bedtimeActive -> "Bedtime is active"
                    blockedByFocus -> "Focus routine is active"
                    paused -> "A parent has paused this app"
                    blockedByDailyCap -> "Daily screen-time cap reached"
                    blockedByCategory -> "Category limit reached"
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
        val dialers: Set<String>,
        val ime: Set<String>,
        val emergency: Set<String>,
    )

    private fun resolveExemptions(context: Context): Exemptions {
        // The same definition the accessibility guard uses: a FallbackHome answer that is
        // really Settings is discarded, and an empty resolver falls back to a query. A pause
        // that suspends the home screen is a phone with no way back, and a launcher exempted
        // only on some images is the inconsistency this shares away.
        val launcher = LauncherPackages.resolve(context.packageManager)
        // Every way this phone places or answers a call, not just the one package that
        // answers ACTION_DIAL: a Samsung image keeps its in-call screen in a package of its
        // own, and suspending that would end the call screen rather than a pause (T41).
        val dialers = DialerPackages.resolve(context)
        val emergency =
            DialerPackages.resolveEmergency(context) + PauseScope.EMERGENCY_PACKAGES
        val ime =
            runCatching {
                context
                    .getSystemService(InputMethodManager::class.java)
                    .enabledInputMethodList
                    .map { it.packageName }
                    .toSet()
            }.getOrDefault(emptySet())
        return Exemptions(
            all =
                setOfNotNull(context.packageName, "com.android.systemui", launcher) +
                    dialers + ime + emergency,
            launcher = launcher,
            dialers = dialers,
            ime = ime,
            emergency = emergency,
        )
    }

    /**
     * Every app on this phone a person can open, including the OEM's own preloads.
     *
     * See [PausablePackages]: the inventory is the launcher's, not "the apps the user
     * installed", because a phone whose parent chose `PauseScope.ALL` should not stay open
     * because the browser arrived with the firmware (R12-A1-04). The emergency floor is
     * subtracted with the exemptions [reconcile] already resolved, so "everything" never
     * includes the way out of the house.
     */
    private fun pausablePackages(
        context: Context,
        exemptions: Exemptions,
    ): Set<String> {
        val manager = context.packageManager
        val launchable =
            PausablePackages.launchable { intent ->
                manager
                    .queryIntentActivities(intent, 0)
                    .mapNotNull { it.activityInfo?.packageName }
            }
        return runCatching {
            PausablePackages.pausableTargets(
                installed = manager.getInstalledApplications(0),
                launchable = launchable,
                applicationId = context.packageName,
                emergencyPackages = exemptions.emergency,
            )
        }.getOrDefault(emptySet())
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
                context.packageName,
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

    fun clear(context: Context): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        return DeviceOwnerStateRestorer.restoreLockTaskPackages(context)
    }
}
