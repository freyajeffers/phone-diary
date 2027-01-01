package com.jeffers.phonediary.apps

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.PhoneDiaryAdmin
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore

/**
 * New-app quarantine, on the phone.
 *
 * A managed phone suspends an app that arrived without a parent's approval, shows Android's
 * own "waiting" dialog rather than a silent refusal, and keeps the fact until the next
 * signed policy names the package or turns quarantine off. Nothing here talks to the
 * network: the inventory upload carries the state, and the parent's answer arrives the way
 * every other answer does — as a policy.
 *
 * Why suspend and not merely notice: a notice leaves the app usable, which is the loophole.
 * Why not uninstall: the child may have paid for it, and a parent who approves should not
 * have to reinstall.
 */
object QuarantineController {
    private const val TAG = "PD_QUARANTINE"

    /** Called from the package-added receiver; a no-op on an ordinary install. */
    fun onPackageAdded(
        context: Context,
        packageName: String,
    ) {
        if (!DeviceOwnerGuard.isOwner(context)) return
        val policy = currentPolicy(context) ?: return
        val decision = decide(context, packageName, policy)
        if (!decision.quarantine) return
        hold(context, packageName)
    }

    /**
     * Re-checks every package this phone is holding.
     *
     * Runs after a policy is applied and at boot, because both are moments the answer can
     * have changed while the phone was not looking: a parent approved the app, the app was
     * uninstalled, or the phone restarted with the suspension still set (Android keeps it,
     * but the app's own record of *why* is what the receipt and the inventory read).
     */
    fun reconcile(context: Context) {
        val store = QuarantineStore(context)
        val waiting = store.packages()
        if (waiting.isEmpty()) return
        if (!DeviceOwnerGuard.isOwner(context)) {
            // Ownership went away (a hand-back that did not finish, or a phone restored
            // from a backup): the app can no longer be suspended, and pretending otherwise
            // would report a waiting app that Android is not holding.
            waiting.forEach(store::clear)
            return
        }
        val policy = currentPolicy(context) ?: return
        waiting.forEach { packageName -> reconcileOne(context, policy, packageName) }
    }

    /**
     * A parent's time-boxed yes releases a held app without approving it for good.
     *
     * The waiting record is dropped so the next inventory upload stops calling it waiting,
     * and the suspension is cleared. When the window closes the ordinary limit takes over
     * again — but nothing re-suspends the app for quarantine, because it did arrive and was
     * let through by a person.
     */
    fun override(
        context: Context,
        packageName: String,
    ) {
        val store = QuarantineStore(context)
        if (!store.isWaiting(packageName)) return
        release(context, packageName)
        store.clear(packageName)
    }

    /** What the inventory upload should mark as waiting. */
    fun pending(context: Context): Set<String> = QuarantineStore(context).packages()

    private fun reconcileOne(
        context: Context,
        policy: ManagedDevicePolicy,
        packageName: String,
    ) {
        val store = QuarantineStore(context)
        if (!PhoneRoles.installed(context, packageName)) {
            store.clear(packageName)
            return
        }
        val decision = decide(context, packageName, policy)
        if (decision.quarantine) {
            hold(context, packageName)
            return
        }
        release(context, packageName)
        store.clear(packageName)
        if (decision.verdict == Quarantine.Verdict.APPROVED) {
            CaptureLog.forContext(context).record("NEW_APP_APPROVED", packageName)
        }
    }

    private fun decide(
        context: Context,
        packageName: String,
        policy: ManagedDevicePolicy,
    ): Quarantine.Decision {
        val info =
            runCatching {
                context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            }.getOrNull()
        val system = info != null && (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        val launchable =
            runCatching { context.packageManager.getLaunchIntentForPackage(packageName) }.getOrNull() != null
        val component = packageName
        return Quarantine.decide(
            packageName = packageName,
            selfPackage = context.packageName,
            isSystem = system,
            isLaunchable = launchable,
            isHome = PhoneRoles.home(context) == component,
            isInputMethod = PhoneRoles.inputMethod(context)?.startsWith("$component/") == true,
            isDialer = PhoneRoles.dialer(context) == component,
            policy = policy,
            hasBudgetRule = PolicyStore(context).rules().containsKey(packageName),
        )
    }

    private fun hold(
        context: Context,
        packageName: String,
    ) {
        val safePackageName = packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = PhoneDiaryAdmin.component(context)
        val store = QuarantineStore(context)
        // The platform shows its own "app is paused" screen; the family's words ride in the
        // child's receipt and in the notification beside it, because this SDK target does
        // not expose a custom suspension dialog.
        val failed =
            runCatching {
                manager.setPackagesSuspended(admin, arrayOf(packageName), true)
            }.getOrElse { error ->
                Log.w(TAG, "could not suspend package")
                CaptureLog.forContext(context).record(
                    "NEW_APP_QUARANTINE_FAILED",
                    "$safePackageName: ${error.javaClass.simpleName}",
                )
                return
            }
        if (failed.contains(packageName)) {
            CaptureLog.forContext(context).record("NEW_APP_QUARANTINE_FAILED", "$safePackageName: not suspendable")
            return
        }
        val held = runCatching { manager.isPackageSuspended(admin, packageName) }.getOrDefault(false)
        if (!held) {
            CaptureLog.forContext(context).record("NEW_APP_QUARANTINE_FAILED", "$safePackageName: read-back refused")
            return
        }
        if (!store.isWaiting(packageName)) {
            store.markWaiting(packageName)
            CaptureLog.forContext(context).record("NEW_APP_QUARANTINED", safePackageName)
        }
    }

    private fun release(
        context: Context,
        packageName: String,
    ) {
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return
        runCatching {
            manager.setPackagesSuspended(PhoneDiaryAdmin.component(context), arrayOf(packageName), false)
        }.onFailure { error -> Log.w(TAG, "could not release $packageName", error) }
    }

    private fun currentPolicy(context: Context): ManagedDevicePolicy? {
        val stored = PolicyStore(context).load()
        return stored?.let { policy -> ManagedDevicePolicy.fromBody(policy.body) }
    }
}

/** The one-line check a caller outside this package needs. */
fun isQuarantined(
    context: Context,
    packageName: String,
): Boolean = QuarantineStore(context).isWaiting(packageName)
