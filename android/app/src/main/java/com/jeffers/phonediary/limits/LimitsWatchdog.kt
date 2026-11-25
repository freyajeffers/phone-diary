package com.jeffers.phonediary.limits

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.MainActivity
import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.AccessibilityState
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.PolicyStoreprivate fun recordTransition(
            context: Context,
            off: Boolean,
import com.jeffers.phonediary.notifications.EventStore
import kotlinx.serialization.json.buildJsonObject
import java.time.Instant
import java.util.UUID

object LimitsWatchdog {
    private const val CHANNEL_ID = "limits"
    const val NOTIFICATION_ID = 4101

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Time limits",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Says when time limits are switched off, so nothing is blocked."
            },
        )
    }

    fun paused(context: Context): Boolean {
        val hasLimits = PolicyStore(context).rules().values.any { it != Int.MAX_VALUE }
        if (!hasLimits) return false
        val resolver = context.contentResolver
        val services =
            Settings.Secure.getString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        val master = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        return !AccessibilityState.isOn(services, master)
    }

    fun refresh(context: Context) {
        val off = paused(context)
        recordTransition(context, off)
        if (!off) {
            clear(context)
            return
        }

        ensureChannel(context)
        val open =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        val notification =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_paused)
                .setContentTitle("Time limits are paused")
                .setContentText("Nothing is being blocked. Turn on Phone Diary under Accessibility.")
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        "Nothing is being blocked. Turn on Phone Diary under Accessibility, " +
                            "then come back — this notice goes away when it is on.",
                    ),
                ).setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()

        val allowed =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.POST_NOTIFICATIONS,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            } else {
                NotificationManagerCompat.from(context).areNotificationsEnabled()
            }
        if (!allowed) return

        runCatching {
            NotificationManagerCompat
                .from(context)
                .notify(
                    NOTIFICATION_ID,
                    notification,
                )
        }
    }

    private fun recordTransition(
                context: Context,
                off: Boolean,
            ){
        val prefs = context.getSharedPreferences("limits_watch", Context.MODE_PRIVATE)
        val previous = prefs.getString(KEY_STATE, null)
        if (previous == off.toString()) return
        prefs.edit().putString(KEY_STATE, off.toString()).apply()

        runCatching {
            val stamp = Instant.now().toString()
            EventStore(context.applicationContext).append(
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = if (off) "GUARD_DISABLED" else "GUARD_ENABLED",
                    observedAt = stamp,
                    recordedAt = stamp,
                    payload = buildJsonObject { },
                ),
            )
        }
    }

    private const val KEY_STATE = "last_state"

    fun clear(context: Context) {
        runCatching {
            NotificationManagerCompat
                .from(context)
                .cancel(NOTIFICATION_ID)
        }
    }
}
