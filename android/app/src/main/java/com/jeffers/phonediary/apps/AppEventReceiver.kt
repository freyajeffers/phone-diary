package com.jeffers.phonediary.apps

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jeffers.phonediary.admin.DeviceOwnerPackageController
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.notifications.EventStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Apps appearing, disappearing, and updating.
 *
 * A package broadcast carries only a package name, so this records what changed.
 * Nothing about the app's contents is involved, and no permission beyond the
 * system broadcast is needed.
 *
 * `ACTION_PACKAGE_REMOVED` also fires for an update in progress (`EXTRA_REPLACING`);
 * recording that as an uninstall would show a parent a removal that never
 * happened, so it is filtered out rather than reported twice.
 */
class AppEventReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)

        val eventType =
            when (intent.action) {
                Intent.ACTION_PACKAGE_ADDED -> if (replacing) "APP_UPDATED" else "APP_INSTALLED"
                Intent.ACTION_PACKAGE_REPLACED -> "APP_UPDATED"
                Intent.ACTION_PACKAGE_REMOVED -> if (replacing) return else "APP_UNINSTALLED"
                else -> return
            }

        val packageName = intent.data?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: return

        if (eventType == "APP_INSTALLED" || eventType == "APP_UPDATED") {
            runCatching { DeviceOwnerPackageController.reapplyIfNeeded(context.applicationContext, packageName) }
        }

        // Nothing is generated that the policy does not ask for. An install event
        // is usage: if the policy does not require usage, this is not collected at
        // all — not collected-then-discarded, which would leave a count behind for
        // data nobody asked for.
        if ("usage" !in PolicyStore(context).requiredCategories()) return

        // A blocked app's installs and removals are not recorded either. The block
        // is about that app, not only about its messages.
        if (CapturePolicy(context).isBlocked(packageName)) return
        val label = labelFor(context, packageName)
        val now = Instant.now().toString()

        val payload: JsonObject =
            buildJsonObject {
                put("package_name", packageName)
                put("label", label)
                // The app is only readable while installed; on removal this is the
                // last chance to know what it was called.
                put("replacing", replacing)
            }

        runCatching {
            EventStore(context).append(
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = eventType,
                    observedAt = now,
                    recordedAt = now,
                    payload = payload,
                ),
            )
        }
    }

    private fun labelFor(
        context: Context,
        packageName: String,
    ): String =
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault(packageName)
}
