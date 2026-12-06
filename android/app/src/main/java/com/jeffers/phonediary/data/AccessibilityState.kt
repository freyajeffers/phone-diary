package com.jeffers.phonediary.data

import android.content.Context
import android.provider.Settings

/**
 * Whether the guard — an accessibility service — is switched on.
 *
 * This exists because the answer is not visible anywhere else. Limits are enforced by
 * [com.jeffers.phonediary.guard.AppGuardService]; with the service off, a parent's
 * published budget does nothing at all, and the app used to say "This phone is set up"
 * regardless. A limit that silently does nothing is the same failure as a sync that
 * silently stops.
 *
 * Pure, so the parsing is testable without an Android runtime: the setting is a
 * colon-separated list of `package/class` component names.
 */
object AccessibilityState {
    /** The component this app registers in its manifest. */
    const val COMPONENT = "com.jeffers.phonediary/com.jeffers.phonediary.guard.AppGuardService"

    /**
     * The answer for a live phone, read from the two settings Android stores it in.
     *
     * Both halves matter. The component list says which services a person switched on;
     * the master flag says whether accessibility is switched on at all. A phone can hold
     * our component in the list while the master switch is off, and a caller that reads
     * only the list reports "granted" for a service that never runs — which is how a
     * parent ends up looking at a limit that does nothing and a screen that says it does.
     *
     * Never throws: a settings read that fails is "off", because claiming the guard works
     * when it cannot be verified is the failure this object exists to prevent.
     */
    fun isOn(context: Context): Boolean =
        runCatching {
            isOn(
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ),
                Settings.Secure.getInt(
                    context.contentResolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0,
                ),
            )
        }.getOrDefault(false)

    /**
     * @param enabledServices `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`, or null
     * @param accessibilityEnabled `Settings.Secure.ACCESSIBILITY_ENABLED` (1 when on)
     */
    fun isOn(
        enabledServices: String?,
        accessibilityEnabled: Int,
    ): Boolean {
        if (accessibilityEnabled != 1) return false
        val entries = enabledServices?.split(':').orEmpty().map { it.trim() }
        val pkg = COMPONENT.substringBefore('/')
        val cls = COMPONENT.substringAfter('/')
        return entries.any { entry ->
            // Some builds store the short class name (".guard.AppGuardService") and some
            // the fully qualified one; both mean the same service.
            val entryPkg = entry.substringBefore('/')
            val entryCls = entry.substringAfter('/', "")
            entryPkg == pkg && (entryCls == cls || entryCls == cls.removePrefix(pkg))
        }
    }
}
