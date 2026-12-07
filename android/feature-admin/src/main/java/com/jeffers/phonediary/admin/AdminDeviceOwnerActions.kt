package com.jeffers.phonediary.admin

import android.content.Context
import com.jeffers.phonediary.guard.DeviceOwnerActions

/**
 * The device-administration side of the guard's bridge.
 *
 * This is the one class that knows both halves: it implements the interface the guard
 * declares and delegates to the policy engine, which is why the guard never imports the
 * administrator and the administrator can keep depending on the guard's ledger.
 */
object AdminDeviceOwnerActions : DeviceOwnerActions {
    override fun isOwner(context: Context): Boolean = DeviceOwnerGuard.isOwner(context)

    override fun rearmIfNeeded(
        context: Context,
        guardOn: Boolean,
    ): Boolean {
        if (!DeviceOwnerGuard.shouldRearm(DeviceOwnerGuard.isOwner(context), guardOn)) return false
        return DeviceOwnerGuard.rearm(context)
    }

    override fun isNativeEnforcement(context: Context): Boolean {
        val native = DeviceOwnerPackageController.isNativeEnforcement(context)
        return native
    }

    override fun reapplyIfNeeded(
        context: Context,
        packageName: String,
    ) {
        DeviceOwnerPackageController.reapplyIfNeeded(context, packageName)
    }

    override fun unsuspend(
        context: Context,
        packages: Set<String>,
    ) = DeviceOwnerPackageController.unsuspend(context, packages)

    override fun reconcile(context: Context) {
        DeviceOwnerPackageController.reconcile(context)
        DeviceOwnerScheduleCoordinator.refresh(context)
    }
}
