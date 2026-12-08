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
import com.jeffers.phonediary.data.AccessibilityState
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.DeviceOwner
import com.jeffers.phonediary.ui.R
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
                context.getString(R.string.notification_limits_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.notification_limits_channel_description)
            },
        )
    }

    fun paused(context: Context): Boolean {
        val hasLimits = PolicyStore(context).rules().values.any { it != Int.MAX_VALUE }
        val resolver = context.contentResolver
        return pausedFrom(
            hasLimits = hasLimits,
            services =
                Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ),
            master = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0),
        )
    }

    /**
     * The decision, without Android around it.
     *
     * Two conditions, both of which can be wrong: a phone with no limits is not "paused"
     * (there is nothing to enforce), and a phone whose service is on is not either. Kept
     * pure because a watchdog that cried wolf on every phone without a policy would teach a
     * family to ignore the one notice that matters.
     */
    fun pausedFrom(
        hasLimits: Boolean,
        services: String?,
        master: Int,
    ): Boolean = hasLimits && !AccessibilityState.isOn(services, master)

    fun accessibilitySettingsAction(): String = Settings.ACTION_ACCESSIBILITY_SETTINGS

    fun accessibilitySettingsIntent(): Intent = Intent(accessibilitySettingsAction())

    /**
     * The same destination, named rather than inferred.
     *
     * A PendingIntent wrapping an implicit intent can be claimed by anything installed
     * that answers the action, so the tap target is resolved to the package that really
     * handles accessibility settings before it is handed to the system. No resolution,
     * no tap target: a notice that cannot be hijacked is worth more than one that always
     * opens something.
     */
    private fun explicitAccessibilitySettingsIntent(context: Context): Intent? {
        val intent = accessibilitySettingsIntent()
        val resolved =
            context.packageManager.resolveActivity(
                intent,
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY,
            ) ?: return null
        return intent.setPackage(resolved.activityInfo.packageName)
    }

    fun refresh(context: Context) {
        // A Device Owner may put the switch back; a normal install may only report. The
        // attempt happens before the notice, so a phone that re-arms itself does not flash
        // "paused" on the way to being fine.
        DeviceOwner.rearmIfNeeded(context, guardOn = !paused(context))

        val off = paused(context)
        recordTransition(context, off)
        if (!off) {
            clear(context)
            return
        }

        ensureChannel(context)
        val open =
            explicitAccessibilitySettingsIntent(context)?.let { intent ->
                PendingIntent.getActivity(
                    context,
                    0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }

        val builder =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_paused)
                .setContentTitle(context.getString(R.string.notification_limits_paused_title))
                .setContentText(context.getString(R.string.notification_limits_paused_text))
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        context.getString(R.string.notification_limits_paused_detail),
                    ),
                ).setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        if (open != null) builder.setContentIntent(open)
        val notification = builder.build()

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
    ) {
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
