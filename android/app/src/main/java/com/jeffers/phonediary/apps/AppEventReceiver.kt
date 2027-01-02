package com.jeffers.phonediary.apps

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.jeffers.phonediary.admin.DeviceOwnerPackageController
import com.jeffers.phonediary.data.CaptureBlocklist
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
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
 * One update is one event. The system sends an update as a removal, an addition and a
 * replacement, all marked `EXTRA_REPLACING` except the last; [AppBroadcast] decides
 * which of those is the update and the other two stop here. A removal that is part of an
 * update is not an uninstall either, so a parent no longer sees an app leave and come
 * back every time it patches itself.
 */
class AppEventReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)

        val kind = AppBroadcast.kindOf(intent.action, replacing) ?: return
        val packageName = intent.data?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: return

        if (kind != AppBroadcast.Kind.UNINSTALLED) {
            runCatching { DeviceOwnerPackageController.reapplyIfNeeded(context.applicationContext, packageName) }
        }

        // Nothing is generated that the policy does not ask for. An install event
        // is usage: if the policy does not require usage, this is not collected at
        // all — not collected-then-discarded, which would leave a count behind for
        // data nobody asked for.
        if ("usage" !in PolicyStore(context).requiredCategories()) return

        // A blocked app's installs and removals are not recorded either. The block
        // is about that app, not only about its messages.
        if (CaptureBlocklist(context).isBlocked(packageName)) return
        val label = labelFor(context, packageName)
        val now = Instant.now().toString()

        val payload: JsonObject =
            buildJsonObject {
                put("package_name", packageName)
                put("label", label)
                put("replacing", replacing)
            }

        runCatching {
            EventStore(context).append(
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = kind.eventType,
                    observedAt = now,
                    recordedAt = now,
                    payload = payload,
                ),
            )
        }
    }

    /**
     * The app's name, falling back to what the last inventory called it.
     *
     * On a removal the package manager has nothing left to answer with, and the label
     * captured by [SyncWorker][com.jeffers.phonediary.sync.SyncWorker] is the only
     * readable name that remains.
     */
    private fun labelFor(
        context: Context,
        packageName: String,
    ): String {
        val installed =
            runCatching {
                val pm = context.packageManager
                val info = pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
                pm.getApplicationLabel(info).toString()
            }.getOrNull()
        return AppLabels.resolve(packageName, installed, AppLabelCache(context).labelFor(packageName))
    }
}
