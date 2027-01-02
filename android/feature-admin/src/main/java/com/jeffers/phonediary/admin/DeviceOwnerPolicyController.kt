package com.jeffers.phonediary.admin

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.EmergencySafetyFloor
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.guard.DialerPackages
import com.jeffers.phonediary.network.AlwaysOnVpnCoordinator
import com.jeffers.phonediary.network.FrpPolicyManager
import com.jeffers.phonediary.network.PrivateDnsManager

/** Serialized Device Owner application with explicit downgrade symmetry. */
object DeviceOwnerPolicyController {
    /**
     * Every restriction this build can ask for, at its newest API.
     *
     * Deliberately the full list rather than the ones a profile sets: this is the set whose
     * *absence* is cleared and restored from the baseline. A name that is missing here is a
     * name offboarding never takes back off.
     */
    private val managedRestrictions = DeviceOwnerDecision.allRestrictions()

    sealed interface Outcome {
        data object NotOwner : Outcome

        data class Applied(
            val restrictions: Set<String>,
        ) : Outcome

        data class Failed(
            val reason: String,
        ) : Outcome
    }

    fun allRequiredMutationsApplied(results: List<Boolean>): Boolean = results.all { it }

    fun apply(
        context: Context,
        policy: ManagedDevicePolicy,
        requiredCategories: Set<String> = emptySet(),
    ): Outcome =
        // One lock for every Device Owner mutation (R5-03). This used to take a private
        // `applyLock`, so `harden()` here could interleave with a `teardown()` that only held
        // the coordinator's lock: the two then applied and removed restrictions in whatever
        // order the threads happened to run. Every writer now shares the coordinator's lock,
        // which is what makes "offboarding either finished or did not start" true.
        DeviceOwnerLifecycleCoordinator.withLock {
            if (!DeviceOwnerGuard.isOwner(context)) return@withLock Outcome.NotOwner
            runCatching { applyManagedPolicy(context, policy, requiredCategories) }
                .getOrElse { error ->
                    CaptureLog.forContext(context).record(
                        "DO_HARDENING_FAILED",
                        "Device Owner policy was not fully applied: ${error.message ?: "unknown error"}",
                    )
                    Outcome.Failed(error.message ?: error.javaClass.simpleName)
                }
        }

    /**
     * Sets the family words and reads them back.
     *
     * The read-back is not decoration: on a vendor image that ignores
     * `setDeviceOwnerLockScreenInfo`, the phone would show nothing and the parent would
     * believe the contact was set. A refusal here does not fail hardening — the family words
     * are courtesy, and a phone must not lose its restrictions over a support sentence — but
     * it is recorded in the receipt by the caller's status screen.
     */
    private fun familyIdentity(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
        iceContact: String?,
    ) {
        runCatching { manager.setOrganizationName(admin, FamilyIdentity.ORGANIZATION) }
        runCatching { manager.setShortSupportMessage(admin, FamilyIdentity.supportMessage()) }
        // Do not overwrite a Lost Mode message with the everyday line: while a phone is
        // reported lost, the only useful sentence is the return instruction.
        if (!LostMode.isEngaged(context)) {
            runCatching { manager.setDeviceOwnerLockScreenInfo(admin, FamilyIdentity.lockScreen(iceContact)) }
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
                privateDnsEnabled = policy.privateDnsHost != null,
                vpnEnabled = policy.vpnPackage != null || policy.webFilter?.enabled == true,
                tetheringLocked = policy.lockTethering,
                // R5-05: whether the policy asks for location decides whether the settings
                // screen may be taken away, so the answer has to come from the same source the
                // permission grants use.
                locationRequired = DeviceOwnerDecision.requiresLocation(requiredCategories),
            )
        val guardrailRestrictions = WifiGuardrails.restrictions(policy.networkGuardrails)
        check(
            applyRestrictions(manager, admin, restrictions + guardrailRestrictions, baselineRestrictions),
        ) { "restriction_readback_failed" }
        val ownerMutationChecks = mutableListOf<Boolean>()
        // A family, not an IT department: the organisation name and support sentence are
        // what Android shows in its own dialogs and in Settings, and the lock screen line
        // is what a person who finds the phone reads before anything else.
        familyIdentity(context, manager, admin, policy.iceContact)
        manager.setAffiliationIds(admin, setOf(DeviceOwnerDecision.AFFILIATION_ID))
        ownerMutationChecks += manager.getAffiliationIds(admin).contains(DeviceOwnerDecision.AFFILIATION_ID)
        manager.setUninstallBlocked(admin, context.packageName, true)
        ownerMutationChecks += manager.isUninstallBlocked(admin, context.packageName)
        // API 30, not API 34: on Android 13 the old guard skipped this entirely and a child
        // could clear this app's storage — the whole local identity — from Settings.
        UserControlSupport.ifAvailable {
            val expectedUserControl =
                DeviceOwnerDecision.userControlDisabledPackages(context.packageName).toSet()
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
        // The three locks that keep a second accessibility service, keyboard or launcher off
        // the phone. Each reads itself back; a refusal here is a hole the policy claims to
        // have closed (R10-ADV1-03, R10-A4-01).
        check(SystemAccessLocks.applyAccessibility(context, manager, admin)) {
            "permitted_accessibility_readback_failed"
        }
        check(SystemAccessLocks.applyInputMethods(context, manager, admin)) { "permitted_input_methods_failed" }
        if (!SystemAccessLocks.pinLauncher(context, manager, admin)) {
            // A phone with two launchers is a phone with two app drawers. Not fatal — some
            // images refuse the pin — but never silent.
            CaptureLog.forContext(context).record(
                "DO_LAUNCHER_PIN_UNSUPPORTED",
                "This phone did not report a pinned home screen back",
            )
        }
        SecondaryProfileWatch.report(context, manager, admin)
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
        applyGuardrailPolicies(context, policy)
        // The camera follows bedtime rather than a schedule of its own, so it is set from
        // the clock at the moment the policy lands and re-set at every bedtime boundary.
        if (!CameraPause.sync(context, policy)) {
            CaptureLog.forContext(context).record(
                "CAMERA_BEDTIME_UNSUPPORTED",
                "This phone did not report the camera switch back",
            )
        }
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
                    policy.hiddenSystemApps + policy.allowedSystemApps + context.packageName,
                ) &&
                DeviceOwnerStateLedger.baselinesReady(
                    DeviceOwnerStateLedger.read(context),
                    requireUserControl = UserControlSupport.available(),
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
            // A downgrade that outlived a reboot is picked up here: the monotonic start does not
            // survive one, and a phone must not stay downgraded because of that (R10-NET-02).
            PrivateDnsManager.resumePendingFallback(context)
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
                    policy.vpnSignerSha256,
                ),
            ) { "vpn_apply_failed" }
        } else if (policy.webFilter?.enabled == true) {
            check(AlwaysOnVpnCoordinator.applyLocalWebFilter(context)) {
                "local_web_filter_vpn_apply_failed"
            }
        } else {
            check(DeviceOwnerNetworkStateRestorer.restoreVpn(context).isEmpty()) {
                "vpn_baseline_restore_failed"
            }
        }
        if (policy.frpAccountIds.isNotEmpty()) {
            check(DeviceOwnerStateLedger.read(context).frpSupported) { "frp_unsupported" }
            check(FrpPolicyManager.apply(context, policy.frpAccountIds)) { "frp_apply_failed" }
        } else {
            check(DeviceOwnerNetworkStateRestorer.restoreFrp(context).isEmpty()) {
                "frp_baseline_restore_failed"
            }
        }
    }

    /**
     * Applies the three controls that are not user restrictions.
     *
     * Each is also cleared when the signed policy no longer configures it: a parent who
     * removes the browser block expects the bundle to come off the browsers, and a floor
     * left at "password required" after the block was deleted would be a rule nobody
     * wrote.
     */
    private fun applyGuardrailPolicies(
        context: Context,
        policy: ManagedDevicePolicy,
    ) {
        val browserPolicy = policy.browserPolicy
        if (browserPolicy != null) {
            check(ManagedBrowserRestrictions.apply(context, browserPolicy)) { "browser_policy_failed" }
        } else {
            ManagedBrowserRestrictions.clear(context)
        }
        val guardrails = policy.networkGuardrails
        if (guardrails != null && !guardrails.isInert) {
            val applied = WifiGuardrails.apply(context, guardrails)
            // UNSUPPORTED is a recorded limitation on an older Android release, not a refusal:
            // the five user restrictions beside it did apply, and failing here would throw the
            // whole policy away over the one control this release cannot express.
            check(applied != WifiGuardrails.Outcome.FAILED) { "wifi_guardrail_failed" }
        } else {
            check(WifiGuardrails.clear(context)) { "wifi_guardrail_clear_failed" }
        }
        val update = policy.osUpdate
        if (update != null) {
            check(OsUpdateControl.apply(context, update)) { "os_update_failed" }
        } else {
            check(OsUpdateControl.clear(context)) { "os_update_clear_failed" }
        }
    }

    /**
     * Grants the runtime permissions a required category needs — and only where the person
     * holding the phone has already said yes to that category.
     *
     * The owner role can grant a runtime permission silently. That is convenient for a
     * notification and it is exactly the wrong thing for a location: a parent's policy
     * arriving over the network would otherwise switch tracking on with no local consent at
     * all (R10-ADV8-02). [CollectionGate] is the same answer the collectors ask, so the
     * permission and the collection cannot disagree.
     */
    private fun applyPermissionGrants(
        manager: DevicePolicyManager,
        admin: android.content.ComponentName,
        context: Context,
        requiredCategories: Set<String>,
    ): Boolean {
        val permissions =
            buildList {
                if (("notifications" in requiredCategories || "notification_text" in requiredCategories) &&
                    CollectionGate.allows("notification_text")
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                val locationRequested =
                    "location" in requiredCategories || "location_precise" in requiredCategories
                val locationConsented =
                    CollectionGate.allows("location") || CollectionGate.allows("location_precise")
                if (locationRequested && locationConsented) {
                    add(Manifest.permission.ACCESS_COARSE_LOCATION)
                    if ("location_precise" in requiredCategories && CollectionGate.allows("location_precise")) {
                        add(Manifest.permission.ACCESS_FINE_LOCATION)
                    }
                    // R5-05: a phone that is not being looked at still needs to place itself
                    // for the diary, and a Device Owner may grant the background permission
                    // directly — there is no runtime prompt for it. Granted only when the
                    // policy asked for background location AND the child consented, so the
                    // permission never arrives ahead of the agreement it depends on.
                    if ("location_background" in requiredCategories &&
                        CollectionGate.allows("location_background")
                    ) {
                        add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    }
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

    internal fun emergencyPackages(context: Context): Set<String> =
        EmergencySafetyFloor
            .unblockablePackages(DialerPackages.resolve(context))

    fun emergencyIntentActions(): Set<String> =
        setOf(
            Intent.ACTION_DIAL,
            "android.intent.action.CALL_EMERGENCY",
        )
}
