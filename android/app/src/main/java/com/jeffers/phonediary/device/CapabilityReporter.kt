package com.jeffers.phonediary.device

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.data.PhoneDiaryApi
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
    private const val ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"
    private const val USAGE_OP = AppOpsManager.OPSTR_GET_USAGE_STATS

    fun snapshot(context: Context): JsonArray =
        describe(
            location = hasLocationPermission(context),
            locationPrecise = hasPreciseLocationPermission(context),
            usageAccess = hasUsageAccess(context),
            notificationAccess = hasNotificationAccess(context),
            accessibility = hasAccessibility(context),
        )

    /**
     * Pure, so the wire shape is testable without an Android runtime. The server refuses
     * an unknown capability name, and a refused name would take the whole report with it
     * — every other capability would silently stop being reported too.
     */
    fun describe(
        location: Boolean,
        locationPrecise: Boolean,
        usageAccess: Boolean,
        notificationAccess: Boolean,
        accessibility: Boolean,
    ): JsonArray =
        buildJsonArray {
            add(capability("location", state(location)))
            add(capability("location_precise", state(locationPrecise)))
            add(capability("usage_access", state(usageAccess)))
            add(capability("notification_access", state(notificationAccess)))
            add(capability("accessibility", state(accessibility)))
            // Ownership travels in the device's `info`, not here: capabilities are grants the
            // phone reports as they change, and ownership is a fixed attribute of the handset
            // (it can only be set before pairing). Two homes for one fact drift apart.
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

    private fun hasLocationPermission(context: Context): Boolean =
        (
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED ||
                hasPreciseLocationPermission(context)
        )

    private fun hasPreciseLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasUsageAccess(context: Context): Boolean {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode =
            runCatching {
                ops.unsafeCheckOpNoThrow(USAGE_OP, Process.myUid(), context.packageName)
            }.getOrNull()
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun hasNotificationAccess(context: Context): Boolean =
        hasNotificationListener(
            context.packageName,
            Settings.Secure.getString(
                context.contentResolver,
                ENABLED_NOTIFICATION_LISTENERS,
            ),
        )

    /**
     * Some Android 16/OEM builds expose an enabled listener through the secure setting and
     * system service, while NotificationManagerCompat returns an incomplete package set. The
     * setting is the user-granted source of truth, so parse its component packages directly.
     */
    internal fun hasNotificationListener(
        packageName: String,
        enabledListeners: String?,
    ): Boolean =
        enabledListeners
            ?.split(':')
            ?.asSequence()
            ?.mapNotNull { component -> component.substringBefore('/').takeIf { it.isNotEmpty() } }
            ?.any { it == packageName }
            ?: false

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
