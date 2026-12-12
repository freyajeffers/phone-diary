package com.jeffers.phonediary.data

/**
 * Decides whether a paused device should block a given app.
 *
 * Kept as pure logic rather than inlined into the accessibility service because
 * this is the rule a parent is trusting: "everything is paused" must still mean
 * "except a phone call", and that is worth a test that does not need a device.
 *
 * The emergency allowlist is hard-coded and not policy-controlled. A pause that
 * can block a call to emergency services is not a feature, and no configuration
 * should be able to reach that state. The list itself lives in
 * [EmergencySafetyFloor] so hiding, suspending and pausing an app all consult one
 * answer rather than three copies of it (R10-ADV8-01). The one thing this list
 * cannot know is what an OEM calls its dialer, so the guard resolves that for the
 * device it is running on ([DialerPackages]) and passes the answer in; the list
 * below is the fallback for a resolution that comes back empty.
 */
object PauseScope {
    /** Never blocked, whatever the policy says. */
    val EMERGENCY_PACKAGES: Set<String> = EmergencySafetyFloor.EMERGENCY_PACKAGES

    const val MANAGED = "managed"
    const val ALL = "all"

    /**
     * @param packageName the app that just came to the foreground
     * @param scope from the policy: [MANAGED] or [ALL]
     * @param managedPackages apps that have a rule in this policy
     * @param exemptPackages resolved for this device: launcher, system UI, keyboards, this app
     * @param dialerPackages resolved for this device: the telecom dialer, the `ACTION_DIAL`
     *   handlers, and the in-call screen ([DialerPackages]). Required rather than defaulted,
     *   because a caller that forgets it silently loses the exemption — which is exactly the
     *   defect this parameter exists to fix.
     */
    fun shouldBlock(
        packageName: String,
        scope: String,
        managedPackages: Set<String>,
        exemptPackages: Set<String>,
        dialerPackages: Set<String>,
    ): Boolean {
        if (packageName in EMERGENCY_PACKAGES) return false
        if (packageName in dialerPackages) return false
        if (packageName in exemptPackages) return false

        return when (scope) {
            ALL -> true
            // Anything unrecognised falls back to the narrower behaviour: a
            // malformed scope must not silently pause the whole phone.
            else -> packageName in managedPackages
        }
    }
}
