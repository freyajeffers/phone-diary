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
 * The two moments worth telling a family about — the request (`ADMIN_DEACTIVATE_REQUESTED`,
 * from the system's confirmation dialog) and the completed deactivation (`ADMIN_DEACTIVATED`)
 * — are queued as ordinary events and flushed before this callback ends ([AdminReceipts],
 * R12-A1-06). They used to be written only to the phone's own receipt, which the uninstall
 * that follows a deactivation erases: the event that says "the guard came off" vanished with
 * the guard, and a parent saw a phone that simply stopped.
 */
class UserSpaceAdmin : DeviceAdminReceiver() {
    override fun onEnabled(
        context: Context,
        intent: Intent,
    ) {
        // The platform just changed the authoritative state; the cache follows it before
        // anything reads it.
        UserSpaceAdminState.read(context)
        // A receipt, not an event: see [receipt].
        receipt(context, ADMIN_ACTIVATED, "Device admin was switched on")
    }

    override fun onDisableRequested(
        context: Context,
        intent: Intent,
    ): CharSequence {
        report(context, ADMIN_DEACTIVATE_REQUESTED, "Someone asked to switch device admin off")
        return DEACTIVATION_NOTICE
    }

    override fun onDisabled(
        context: Context,
        intent: Intent,
    ) {
        // The admin is gone by the time this runs, but a concurrent read (the offer card
        // resuming) may have written `true` a moment ago: the platform decides, and the
        // decision is a pure function so the race is pinned by a test.
        val decision =
            UserSpaceAdminState.deactivation(
                platformActive = UserSpaceAdminState.isActive(context),
                cachedActive = UserSpaceAdminState.cached(context),
            )
        if (decision.clearCache) UserSpaceAdminState.clear(context)
        if (decision.notifyFamily) {
            report(context, ADMIN_DEACTIVATED, "Device admin was switched off")
        } else {
            receipt(context, ADMIN_DEACTIVATED, "Device admin was switched off")
        }
    }

    /**
     * The child's receipt and the family's event, in that order, and neither one fatal.
     *
     * A receipt that cannot be written must not crash the system's device-admin dialog, and a
     * queue that will not open must not either — the dialog is the moment the platform has
     * already decided to ask, and failing here would turn a deterrence into a crash.
     *
     * The expedited sync runs inside `goAsync()`: the platform keeps this process alive for
     * the pending result, so the event can leave the phone after the callback returns without
     * blocking the main thread (which is an ANR, not a sync).
     */
    private fun report(
        context: Context,
        type: String,
        label: String,
    ) {
        val appContext = context.applicationContext
        AdminReceipts.runOffMain(null) {
            runCatching { CaptureLog.forContext(appContext).record(type, label) }
        }
        // The pending result keeps this process alive after the callback returns, so the
        // event queue write and expedited sync run off the main thread instead of blocking it
        // (an ANR, not a sync).
        val pending = runCatching { goAsync() }.getOrNull()
        runCatching { AdminReceipts.record(context, type, pending) }
    }

    /**
     * The phone's own receipt only.
     *
     * `ADMIN_ACTIVATED` is deliberately not queued. The server's event vocabulary is closed
     * (`event_type_allowed`), and the two types a family can act on — the request and the
     * completed removal — are the two it names. An event type the server refuses is not a
     * harmless extra: it is a poison pill, so the whole batch behind it is refused, the row is
     * quarantined, and a parent reading the diary gets a `QUEUE_QUARANTINED` line instead of the
     * guard-off receipt this exists to deliver.
     */
    private fun receipt(
        context: Context,
        type: String,
        label: String,
    ) {
        val appContext = context.applicationContext
        val pending = runCatching { goAsync() }.getOrNull()
        AdminReceipts.runOffMain(pending) {
            runCatching { CaptureLog.forContext(appContext).record(type, label) }
        }
    }

    companion object {
        /** The system shows this on the confirmation before the admin is switched off. */
        const val DEACTIVATION_NOTICE: String =
            "Phone Diary records what your family agreed to. This phone's receipt will " +
                "show that this was switched off, and the family will be told too. Android " +
                "will then stop asking before the app is removed."

        const val ADMIN_ACTIVATED = AdminReceipts.ACTIVATED
        const val ADMIN_DEACTIVATE_REQUESTED = AdminReceipts.DEACTIVATE_REQUESTED
        const val ADMIN_DEACTIVATED = AdminReceipts.DEACTIVATED

        fun component(context: Context): ComponentName = ComponentName(context, UserSpaceAdmin::class.java)
    }
}
