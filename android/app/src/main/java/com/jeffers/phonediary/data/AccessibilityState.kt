package com.jeffers.phonediary.data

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
