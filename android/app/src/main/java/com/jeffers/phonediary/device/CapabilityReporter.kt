package com.jeffers.phonediary.device

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.location.LocationCollector
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What this phone is actually able to collect, as opposed to what the policy asks for.
 *
 * The gap between the two is invisible today: a parent turns location on, nothing
 * arrives, and there is nothing to read — the diary can describe an event, not an
 * absence. Reporting these states lets the portal say "this phone cannot collect
 * location: the permission is switched off", which is the difference between a bug
 * report and a one-tap fix.
 *
 * Best effort by design: a phone that cannot report this must still sync its events.
 */
object CapabilityReporter {
    private const val ACCESSIBILITY_SERVICE = "com.jeffers.phonediary/com.jeffers.phonediary.guard.AppGuardService"
    private const val USAGE_OP = AppOpsManager.OPSTR_GET_USAGE_STATS

    fun snapshot(context: Context): JsonArray =
        describe(
            location = LocationCollector(context).hasPermission(),
            usageAccess = hasUsageAccess(context),
            notificationAccess = hasNotificationAccess(context),
            accessibility = hasAccessibility(context),
            deviceOwner = DeviceOwnerGuard.isOwner(context),
        )

    /**
     * Pure, so the wire shape is testable without an Android runtime. The server refuses
     * an unknown capability name, and a refused name would take the whole report with it
     * — every other capability would silently stop being reported too.
     */
    fun describe(
        location: Boolean,
        usageAccess: Boolean,
        notificationAccess: Boolean,
        accessibility: Boolean,
        deviceOwner: Boolean = false,
    ): JsonArray =
        buildJsonArray {
            add(capability("location", state(location)))
            add(capability("usage_access", state(usageAccess)))
            add(capability("notification_access", state(notificationAccess)))
            add(capability("accessibility", state(accessibility)))
            // Not permission the child grants: whether this phone is managed. The portal's
            // page needs it to stop saying "has not reported" on a phone that has.
            add(capability("device_owner", state(deviceOwner)))
        }

    private fun state(allowed: Boolean) = if (allowed) "granted" else "denied"

    /** Never throws: a capability report is not worth failing a sync over. */
    fun report(
        api: PhoneDiaryApi,
        context: Context,
    ) {
        runCatching {
            api.rpc(
                "rpc_report_capabilities_v1",
                buildJsonObject { put("p_capabilities", snapshot(context)) },
            )
        }
    }

    private fun capability(
        name: String,
        state: String,
    ) = buildJsonObject {
        put("capability", name)
        put("state", state)
    }

    private fun hasUsageAccess(context: Context): Boolean {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode =
            runCatching {
                ops.unsafeCheckOpNoThrow(USAGE_OP, Process.myUid(), context.packageName)
            }.getOrNull()
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun hasNotificationAccess(context: Context): Boolean =
        runCatching {
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
        }.getOrDefault(false)

    private fun hasAccessibility(context: Context): Boolean =
        runCatching {
            val enabled =
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ) ?: return false
            enabled.split(':').any { it.equals(ACCESSIBILITY_SERVICE, ignoreCase = true) }
        }.getOrDefault(false)
}
