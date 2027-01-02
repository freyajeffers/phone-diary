package com.jeffers.phonediary.dns

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.MainActivity
import com.jeffers.phonediary.ui.R

/**
 * Visible child-device notification when the local DNS filter blocks a domain.
 *
 * Shows the blocked domain, the human-readable reason (custom blocklist or content category),
 * and a "Request access" action button that submits a website unblock request to the parent
 * portal's `/requests` queue.
 */
object BlockedDomainNotifier {
    const val CHANNEL_ID = "pd_web_filter"
    private const val CHANNEL_NAME = "Website filter"
    private const val CHANNEL_DESCRIPTION = "Shows when a website is blocked and lets you ask a parent for access."
    private const val NOTIFICATION_BASE_ID = 4300
    private const val NOTIFICATION_BUCKETS = 32
    private const val UNBLOCKED_NOTIFICATION_ID = 4399

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = CHANNEL_DESCRIPTION
            },
        )
    }

    fun notifyBlocked(
        context: Context,
        domain: String,
        reason: String,
    ) {
        if (!canPostNotifications(context)) return
        ensureChannel(context)

        val notificationId = notificationIdFor(domain)
        val openIntent =
            PendingIntent.getActivity(
                context,
                notificationId,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val requestIntent =
            PendingIntent.getBroadcast(
                context,
                notificationId,
                Intent(context, WebsiteUnblockRequestReceiver::class.java).apply {
                    action = WebsiteUnblockRequestReceiver.ACTION_REQUEST_UNBLOCK
                    putExtra(WebsiteUnblockRequestReceiver.EXTRA_DOMAIN, domain)
                    putExtra(WebsiteUnblockRequestReceiver.EXTRA_REASON, reason)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val reasonText = humanReason(reason)
        val notification =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_phone_diary)
                .setContentTitle("Website blocked: $domain")
                .setContentText("Blocked by $reasonText. Tap Request access to ask a parent.")
                .setStyle(
                    NotificationCompat
                        .BigTextStyle()
                        .bigText("$domain was blocked on this device ($reasonText). You can ask a parent to allow it."),
                )
                .setContentIntent(openIntent)
                .addAction(0, "Request access", requestIntent)
                .setAutoCancel(true)
                .build()

        runCatching { NotificationManagerCompat.from(context).notify(notificationId, notification) }
    }

    fun notifyRequestSent(
        context: Context,
        domain: String,
        alreadyPending: Boolean = false,
    ) {
        if (!canPostNotifications(context)) return
        ensureChannel(context)
        val message =
            if (alreadyPending) {
                "Your request for $domain is already waiting for a parent."
            } else {
                "Asked a parent to allow $domain."
            }
        val notification =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_phone_diary)
                .setContentTitle("Access requested: $domain")
                .setContentText(message)
                .setAutoCancel(true)
                .build()
        runCatching { NotificationManagerCompat.from(context).notify(notificationIdFor(domain), notification) }
    }

    fun notifyWebsiteUnblocked(
        context: Context,
        domain: String,
    ) {
        if (!canPostNotifications(context)) return
        ensureChannel(context)
        val notification =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_phone_diary)
                .setContentTitle("Website allowed: $domain")
                .setContentText("A parent allowed access to $domain on this phone.")
                .setAutoCancel(true)
                .build()
        runCatching { NotificationManagerCompat.from(context).notify(UNBLOCKED_NOTIFICATION_ID, notification) }
    }

    private fun humanReason(reason: String): String =
        when {
            reason == "custom_blocklist" -> "family blocklist"
            reason.startsWith("category:") ->
                "${reason.removePrefix("category:").replace('_', ' ')} filter"
            else -> "family website filter"
        }

    private fun notificationIdFor(domain: String): Int =
        NOTIFICATION_BASE_ID + (domain.hashCode().and(Int.MAX_VALUE) % NOTIFICATION_BUCKETS)

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }
}
