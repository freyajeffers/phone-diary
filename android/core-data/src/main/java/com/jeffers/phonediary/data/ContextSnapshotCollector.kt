package com.jeffers.phonediary.data

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Pure scheduling decision for the server's context-snapshot floor. */
object ContextSnapshotDecision {
    const val MIN_INTERVAL_SECONDS = 60L
    const val DEFAULT_INTERVAL_SECONDS = 900L

    fun isDue(
        lastReportedAtMillis: Long,
        nowMillis: Long,
        intervalSeconds: Long = DEFAULT_INTERVAL_SECONDS,
    ): Boolean {
        if (lastReportedAtMillis <= 0L) return true
        return nowMillis - lastReportedAtMillis >=
            intervalSeconds.coerceIn(MIN_INTERVAL_SECONDS, 3600L) * 1000L
    }
}

/**
 * Reads only the closed context vocabulary accepted by rpc_report_context_snapshot_v1.
 * A failed platform read is represented explicitly instead of removing the field.
 */
class ContextSnapshotCollector(
    private val context: Context,
) {
    fun collect(): JsonObject =
        buildJsonObject {
            put("battery_pct", field { batteryPercent() })
            put("is_charging", field { JsonPrimitive(isCharging()) })
            put("battery_saver", field { JsonPrimitive(batterySaver()) })
            put("network_type", field { JsonPrimitive(networkType()) })
            put("dnd_mode", field { JsonPrimitive(dndMode()) })
            put("screen_rotation", field { JsonPrimitive(screenRotation()) })
            put("theme_mode", field { JsonPrimitive(themeMode()) })
            put("fold_state", unavailable())
            put("sensors", unavailable())
        }

    private fun field(read: () -> JsonElement): JsonObject =
        runCatching {
            buildJsonObject {
                put("state", "ok")
                put("value", read())
            }
        }.getOrElse { unavailable(it) }

    private fun unavailable(error: Throwable? = null): JsonObject =
        buildJsonObject {
            put(
                "state",
                if (error is SecurityException) "permission_denied" else "unavailable",
            )
        }

    private fun batteryPercent(): JsonElement {
        val manager = context.getSystemService(BatteryManager::class.java)
        val value =
            manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                ?: error("battery unavailable")
        require(value in 0..100)
        return JsonPrimitive(value)
    }

    private fun isCharging(): Boolean {
        val intent =
            context.registerReceiver(
                null,
                android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ) ?: error("battery unavailable")
        return intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1) in
            setOf(BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL)
    }

    private fun batterySaver(): Boolean {
        val manager =
            context.getSystemService(PowerManager::class.java)
                ?: error("power unavailable")
        return manager.isPowerSaveMode
    }

    private fun networkType(): String {
        val manager =
            context.getSystemService(ConnectivityManager::class.java)
                ?: return "none"
        val network = manager.activeNetwork ?: return "none"
        val caps = manager.getNetworkCapabilities(network) ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    private fun dndMode(): String {
        val manager =
            context.getSystemService(NotificationManager::class.java)
                ?: error("notification unavailable")
        return when (manager.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE -> "total_silence"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
            else -> "off"
        }
    }

    private fun screenRotation(): String =
        when (context.resources.configuration.orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> "landscape"
            Configuration.ORIENTATION_PORTRAIT -> "portrait"
            else -> "undetermined"
        }

    private fun themeMode(): String {
        val nightMask =
            context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return if (nightMask == Configuration.UI_MODE_NIGHT_YES) "dark" else "light"
    }
}
