package com.jeffers.phonediary.guard

import android.content.Context

/**
 * The Device Owner actions the guard needs, and cannot own.
 *
 * Being a Device Owner is the only way to suspend a package or to put the accessibility
 * switch back after a phone turns it off. The code that performs those writes is the
 * device-administration engine in `:feature-admin`, which depends on this module — so the
 * guard cannot call it directly without making the two a cycle, and a cycle is the thing a
 * module split exists to prevent.
 *
 * The app installs one implementation at process start ([DeviceOwner.install]). Until then
 * — and on every ordinary install, forever — the answer is "not an owner": no write is
 * attempted, which is exactly what a phone without provisioning should do.
 */
interface DeviceOwnerActions {
    /** True when this app is the phone's owner; false on any ordinary install. */
    fun isOwner(context: Context): Boolean

    /**
     * Puts the accessibility switch back when the phone is an owner and the guard is off.
     *
     * @return true only when the write completed and read back as enabled.
     */
    fun rearmIfNeeded(
        context: Context,
        guardOn: Boolean,
    ): Boolean

    /** True when enforcement runs through Device Owner package suspension rather than an overlay. */
    fun isNativeEnforcement(context: Context): Boolean

    /** Re-applies suspension for one package, when native enforcement is in force. */
    fun reapplyIfNeeded(
        context: Context,
        packageName: String,
    )

    /** Releases packages the guard no longer blocks. */
    fun unsuspend(
        context: Context,
        packages: Set<String>,
    )

    /**
     * Re-applies package governance and the schedule after boot or unlock.
     *
     * A managed phone can come back from a restart with its suspension and Focus Mode
     * schedule stale, and the lock screen is the first moment Android lets the owner act.
     */
    fun reconcile(context: Context)
}

/**
 * The installed Device Owner actions.
 *
 * A plain static holder rather than dependency injection: an accessibility service is
 * constructed by the platform, not by the app, so there is no constructor to hand it to.
 * [install] runs once from the application's `onCreate`, which the platform guarantees
 * before any service, receiver or activity in the process.
 */
object DeviceOwner {
    private val unmanaged =
        object : DeviceOwnerActions {
            override fun isOwner(context: Context): Boolean = false

            override fun rearmIfNeeded(
                context: Context,
                guardOn: Boolean,
            ): Boolean = false

            override fun isNativeEnforcement(context: Context): Boolean = false

            override fun reapplyIfNeeded(
                context: Context,
                packageName: String,
            ) = Unit

            override fun unsuspend(
                context: Context,
                packages: Set<String>,
            ) = Unit

            override fun reconcile(context: Context) = Unit
        }

    @Volatile
    private var actions: DeviceOwnerActions = unmanaged

    fun install(actions: DeviceOwnerActions) {
        this.actions = actions
    }

    fun isOwner(context: Context): Boolean = actions.isOwner(context)

    fun rearmIfNeeded(
        context: Context,
        guardOn: Boolean,
    ): Boolean = actions.rearmIfNeeded(context, guardOn)

    fun isNativeEnforcement(context: Context): Boolean = actions.isNativeEnforcement(context)

    fun reapplyIfNeeded(
        context: Context,
        packageName: String,
    ) = actions.reapplyIfNeeded(context, packageName)

    fun unsuspend(
        context: Context,
        packages: Set<String>,
    ) = actions.unsuspend(context, packages)

    fun reconcile(context: Context) = actions.reconcile(context)
}
