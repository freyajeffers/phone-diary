package com.jeffers.phonediary.admin

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.jeffers.phonediary.data.CaptureLog

/**
 * The ordinary-install device admin: deterrence, not enforcement.
 *
 * An active device administrator cannot be uninstalled in one tap — Android has to be told to
 * deactivate it first — and that one extra decision is the whole feature. It is offered on a
 * phone that is *not* a Device Owner, because on a managed phone the owner role already
 * blocks removal and, more importantly, already stops the child from clearing the app.
 *
 * What this deliberately is not: a policy controller. `res/xml/device_admin_user_space.xml`
 * requests no policies, so the receiver cannot lock, wipe, disable the camera or write a
 * secure setting. `dumpsys deviceadmin` on a phone that accepted the offer will show the
 * admin; it will not show any policy in force, and nothing about what the phone records
 * changes.
 *
 * The two moments worth recording are kept in the child's own receipt, which is where the
 * family already reads the truth: the request (`ADMIN_DEACTIVATE_REQUESTED`, from the
 * system's confirmation dialog) and the completed deactivation (`ADMIN_DEACTIVATED`).
 *
 * The receipt is local. The portal does not report the admin state yet, so a deactivation is
 * not a notification to a parent, and nothing here claims it is: a sync would upload nothing
 * new, and a claim the portal cannot keep would be worse than no claim. Reporting it to the
 * family is a separate surface change.
 */
class UserSpaceAdmin : DeviceAdminReceiver() {
    override fun onEnabled(
        context: Context,
        intent: Intent,
    ) {
        record(context, ADMIN_ACTIVATED, "Device admin was switched on")
    }

    override fun onDisableRequested(
        context: Context,
        intent: Intent,
    ): CharSequence {
        record(context, ADMIN_DEACTIVATE_REQUESTED, "Someone asked to switch device admin off")
        return DEACTIVATION_NOTICE
    }

    override fun onDisabled(
        context: Context,
        intent: Intent,
    ) {
        record(context, ADMIN_DEACTIVATED, "Device admin was switched off")
    }

    /**
     * Best effort by design: a receipt that cannot be written must not crash the system's
     * device-admin dialog.
     */
    private fun record(
        context: Context,
        type: String,
        label: String,
    ) {
        runCatching { CaptureLog.forContext(context).record(type, label) }
    }

    companion object {
        /** The system shows this on the confirmation before the admin is switched off. */
        const val DEACTIVATION_NOTICE: String =
            "Phone Diary records what your family agreed to. This phone's receipt will " +
                "show that this was switched off, and Android will stop asking before the app " +
                "is removed."

        const val ADMIN_ACTIVATED = "ADMIN_ACTIVATED"
        const val ADMIN_DEACTIVATE_REQUESTED = "ADMIN_DEACTIVATE_REQUESTED"
        const val ADMIN_DEACTIVATED = "ADMIN_DEACTIVATED"

        fun component(context: Context): ComponentName = ComponentName(context, UserSpaceAdmin::class.java)
    }
}
