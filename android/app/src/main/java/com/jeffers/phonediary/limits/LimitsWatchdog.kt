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
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.notifications.EventStore
import kotlinx.serialization.json.buildJsonObject
import java.time.Instant
import java.util.UUID

/**
 * The watchdog: "limits are not being enforced" has to reach the phone, not only the portal.
 *
 * With the accessibility service off, nothing stops a limited app from opening, and the app
 * is only where a person happens to look. This posts a persistent notice on the handset —
 * so the child sees the state rather than inferring it, and the parent's overview shows the
 * same fact from the capability the device reports. Deliberately not silent: a watchdog that
 * re-armed enforcement behind the child's back would contradict what this app promises her.
 *
 * Android 13+ needs POST_NOTIFICATIONS; without it this is a no-op rather than a crash.
 */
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

    /** True when the phone has a policy with app limits and the service that enforces it is off. */
    fun paused(context: Context): Boolean {
        // `rules()` is daily_budget_seconds. A zero budget is still a limit — "closed for the
        // day" — and is exactly the kind that must not go unenforced. Only the sentinel for
        // "no limit" is excluded.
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

    /** Posts or clears the notice to match the current state. Safe to call often. */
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

        // Ask explicitly rather than only catching: on Android 13+ this is a runtime grant
        // the child may have declined, and a lint error here is the same fact stated early.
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
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }

    /**
     * Tells the parent, not only the child.
     *
     * The notice on the handset was the whole story before: a parent learned that limits had
     * stopped only by opening the overview on a day they happened to look. A transition is an
     * event — written once when the state changes, not on every check — so the diary and the
     * family card can say "time limits were switched off two hours ago", which is the
     * question a parent actually has.
     *
     * Recorded as the phone's own observation. It does not claim who turned it off: the
     * setting can be changed by the child, by a parent, or cleared by an app update.
     */
    private fun recordTransition(context: Context, off: Boolean) {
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
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }
}
