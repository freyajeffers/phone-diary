package com.jeffers.phonediary.admin

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import com.jeffers.phonediary.data.CaptureLog

/**
 * The Device Owner locks that keep a second accessibility service, keyboard or launcher off a
 * phone whose policy names the ones it trusts (R10-ADV1-03, R10-A4-01).
 *
 * Each is a DPM control rather than a secure-settings write, because a secure-settings write
 * is exactly what Android 13 started ignoring (see [DeviceOwnerGuard]). Each is also released
 * before ownership goes away: a permitted list left behind after `clearDeviceOwnerApp()` is a
 * phone nobody can change any more.
 */
object SystemAccessLocks {
    /**
     * Which accessibility packages remain permitted.
     *
     * Ours is the only one this policy speaks for, so locking to it alone would be a phone
     * that cannot run TalkBack — an accessibility control that disables accessibility
     * services is worse than the bypass it closes. The permitted set is therefore this app,
     * everything the child already had switched on, and every system-installed service. What
     * it stops is the case the audit found: a co-installed app registering a *new* service
     * that can read the whole screen.
     */
    fun permittedAccessibility(
        ownPackage: String,
        enabledPackages: Collection<String>,
        systemPackages: Collection<String>,
        installed: Collection<String>,
    ): List<String> =
        (setOf(ownPackage) + enabledPackages + systemPackages)
            .filter { it.isNotBlank() && it in installed }
            .distinct()
            .sorted()

    fun applyAccessibility(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
    ): Boolean {
        val services =
            runCatching {
                context.packageManager
                    .queryIntentServices(Intent(ACTION_ACCESSIBILITY_SERVICE), PackageManager.ResolveInfoFlags.of(0))
                    .mapNotNull { it.serviceInfo?.applicationInfo }
            }.getOrDefault(emptyList())
        val installed = services.map { it.packageName }.toSet()
        val system =
            services
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 }
                .map { it.packageName }
                .toSet()
        val enabled =
            runCatching { enabledAccessibilityPackages(context) }.getOrDefault(emptyList())
        val permitted = permittedAccessibility(context.packageName, enabled, system, installed)
        // An empty list means "permit nothing", which would switch accessibility off. When
        // the device reports no services at all, clear the restriction instead of enforcing it.
        if (permitted.isEmpty()) return clearAccessibility(manager, admin)
        val applied = runCatching { manager.setPermittedAccessibilityServices(admin, permitted) }.getOrDefault(false)
        val readBack =
            runCatching { manager.getPermittedAccessibilityServices(admin)?.toSet() == permitted.toSet() }
                .getOrDefault(false)
        return applied && readBack
    }

    fun clearAccessibility(
        manager: DevicePolicyManager,
        admin: ComponentName,
    ): Boolean =
        runCatching {
            manager.setPermittedAccessibilityServices(admin, null)
            manager.getPermittedAccessibilityServices(admin) == null
        }.getOrDefault(false)

    /**
     * Which keyboards remain permitted: the ones the phone already has switched on, which is
     * the set a child can actually type with.
     */
    fun applyInputMethods(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
    ): Boolean {
        val enabled =
            runCatching {
                context
                    .getSystemService(InputMethodManager::class.java)
                    .enabledInputMethodList
                    .map { it.packageName }
                    .distinct()
            }.getOrDefault(emptyList())
        if (enabled.isEmpty()) return clearInputMethods(manager, admin)
        val applied = runCatching { manager.setPermittedInputMethods(admin, enabled) }.getOrDefault(false)
        val readBack =
            runCatching { manager.getPermittedInputMethods(admin)?.toSet() == enabled.toSet() }
                .getOrDefault(false)
        return applied && readBack
    }

    fun clearInputMethods(
        manager: DevicePolicyManager,
        admin: ComponentName,
    ): Boolean =
        runCatching {
            manager.setPermittedInputMethods(admin, null)
            manager.getPermittedInputMethods(admin) == null
        }.getOrDefault(false)

    /**
     * Pins the launcher that is on the phone now.
     *
     * A policy that hides apps is only as good as the home screen: a second launcher installed
     * later can start them from its own drawer. `addPersistentPreferredActivity` is
     * intentionally reachable only by the owner, and it must be cleared before ownership is
     * released or the phone keeps a home screen nobody chose.
     */
    fun pinLauncher(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
    ): Boolean {
        val launcher = homePackage(context.packageManager) ?: return false
        val activity = homeActivity(context.packageManager, launcher) ?: return false
        val filter =
            IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
        return runCatching {
            manager.addPersistentPreferredActivity(admin, filter, ComponentName(launcher, activity))
            homePackage(context.packageManager) == launcher
        }.getOrDefault(false)
    }

    fun clearLauncher(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
    ): Boolean {
        val launcher = homePackage(context.packageManager) ?: return true
        return runCatching {
            manager.clearPackagePersistentPreferredActivities(admin, launcher)
            true
        }.getOrDefault(false)
    }

    /** The home screen this phone resolves right now, or null when it cannot say. */
    fun homePackage(packageManager: PackageManager): String? =
        runCatching {
            packageManager
                .resolveActivity(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                    PackageManager.ResolveInfoFlags.of(0),
                )?.activityInfo
                ?.packageName
        }.getOrNull()

    private fun homeActivity(
        packageManager: PackageManager,
        packageName: String,
    ): String? =
        runCatching {
            packageManager
                .queryIntentActivities(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                    PackageManager.ResolveInfoFlags.of(0),
                ).firstOrNull { it.activityInfo?.packageName == packageName }
                ?.activityInfo
                ?.name
        }.getOrNull()

    private fun enabledAccessibilityPackages(context: Context): List<String> =
        Settings.Secure
            .getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty()
            .split(':')
            .mapNotNull { entry -> entry.substringBefore('/').takeIf(String::isNotBlank) }

    private const val ACTION_ACCESSIBILITY_SERVICE = "android.accessibilityservice.AccessibilityService"
}

/**
 * Reports a second user or container on a phone whose policy is meant to be the only one.
 *
 * Detection is what makes the restriction verifiable: on an image that ignores
 * `no_add_clone_profile`, the phone can still say what it sees (R10-ADV1-01).
 */
object SecondaryProfileWatch {
    /** Users beyond the one this policy speaks for. */
    fun extraUsers(userCount: Int): Int = (userCount - 1).coerceAtLeast(0)

    /**
     * How many users this phone has, as the Device Owner may ask.
     *
     * `UserManager.getUserCount()` is gated on `MANAGE_USERS`, which is a signature permission
     * no ordinary app can hold — lint is right about the manifest and wrong about this caller:
     * a Device Owner is granted the call by the platform. The read is also wrapped, because an
     * image that refuses it must mean "no extra profiles", not a crash on every policy apply.
     */
    @SuppressLint("MissingPermission")
    fun userCount(userManager: UserManager): Int = runCatching { userManager.userCount }.getOrDefault(1)

    fun report(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
    ) {
        val userManager = context.getSystemService(UserManager::class.java) ?: return
        val extra = extraUsers(userCount(userManager))
        if (extra <= 0) return
        CaptureLog.forContext(context).record(
            "SECONDARY_PROFILE_DETECTED",
            "$extra additional user profile(s) visible to the phone's owner",
        )
        // Restate the restrictions this platform knows, so a profile that appeared is closed
        // again rather than merely noted.
        runCatching { manager.addUserRestriction(admin, DeviceOwnerRestrictions.USER_SWITCH) }
        if (Build.VERSION.SDK_INT >= DeviceOwnerDecision.API_CLONE_PROFILE) {
            runCatching { manager.addUserRestriction(admin, DeviceOwnerRestrictions.ADD_CLONE_PROFILE) }
        }
        if (Build.VERSION.SDK_INT >= DeviceOwnerDecision.API_PRIVATE_PROFILE) {
            runCatching { manager.addUserRestriction(admin, DeviceOwnerRestrictions.ADD_PRIVATE_PROFILE) }
        }
    }
}
