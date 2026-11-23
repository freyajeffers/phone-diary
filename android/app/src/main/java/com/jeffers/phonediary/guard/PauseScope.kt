package com.jeffers.phonediary.guard

/**
 * Decides whether a paused device should block a given app.
 *
 * Kept as pure logic rather than inlined into the accessibility service because
 * this is the rule a parent is trusting: "everything is paused" must still mean
 * "except a phone call", and that is worth a test that does not need a device.
 *
 * The emergency allowlist is hard-coded and not policy-controlled. A pause that
 * can block a call to emergency services is not a feature, and no configuration
 * should be able to reach that state.
 */
object PauseScope {
    /** Never blocked, whatever the policy says. */
    val EMERGENCY_PACKAGES: Set<String> =
        setOf(
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.emergency",
            "com.android.incallui",
        )

    const val MANAGED = "managed"
    const val ALL = "all"

    /**
     * @param packageName the app that just came to the foreground
     * @param scope from the policy: [MANAGED] or [ALL]
     * @param managedPackages apps that have a rule in this policy
     * @param exemptPackages resolved for this device: launcher, system UI, this app
     */
    fun shouldBlock(
        packageName: String,
        scope: String,
        managedPackages: Set<String>,
        exemptPackages: Set<String>,
    ): Boolean {
        if (packageName in EMERGENCY_PACKAGES) return false
        if (packageName in exemptPackages) return false

        return when (scope) {
            ALL -> true
            // Anything unrecognised falls back to the narrower behaviour: a
            // malformed scope must not silently pause the whole phone.
            else -> packageName in managedPackages
        }
    }
}
