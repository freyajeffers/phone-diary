package com.jeffers.phonediary.admin

/**
 * Whether this phone may pair again from its own screen.
 *
 * On a managed handset "pair again" is not a convenience: it clears the device store, and
 * Device Owner survives that. The phone is then still governed by a policy it can no longer
 * fetch, still unable to remove the app, and unable to check in — a handset a parent fixes
 * only by factory-resetting it (R9-AN-01). Worse, the action was reachable by anyone holding
 * the unlocked phone, so a child could press it during a pause.
 *
 * Re-pairing a managed phone is therefore a portal action (`unenroll_device_owner`, which the
 * portal signs and the phone verifies), and this object is the one place that decides it: the
 * screen asks it before drawing the action, and the composition root asks it again before
 * clearing anything, so a stale screen cannot outvote the check.
 */
object DeviceOwnerPairing {
    fun rePairAllowed(isDeviceOwner: Boolean): Boolean = !isDeviceOwner

    /**
     * What the screen says where the action would have been.
     *
     * Naming where the action *does* live is the difference between a hidden button and a
     * dead end: a family that has to re-pair a managed handset needs to know it is the
     * parent's page, not this screen, that does it.
     */
    const val MANAGED_SENTENCE: String =
        "This phone is managed by your family, so pairing it again is done from the parent's " +
            "portal. Ask a parent to release it here first."
}
