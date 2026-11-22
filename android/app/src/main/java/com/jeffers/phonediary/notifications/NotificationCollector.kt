package com.jeffers.phonediary.notifications

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.SyncJson
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Records that an app posted a notification, and — only with explicit consent —
 * what it said.
 *
 * Notification text is the most invasive thing this product can collect: it is
 * other people's words landing on a child's phone. So the default is app and
 * timestamp, and the text is opt-in per device, recorded as a consent row the
 * server enforces independently.
 *
 * What is deliberately never captured: our own notifications, ongoing/foreground
 * service notifications (they are state, not messages), and anything from the
 * system UI.
 */
class NotificationCollector : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return

        if (pkg == applicationContext.packageName) return
        if (pkg == SYSTEM_UI) return
        // Ongoing notifications are things like "music playing" or "charging":
        // persistent state rather than something a person was told.
        if (sbn.isOngoing) return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        // The policy decides whether notifications are collected at all; the
        // consent record decides whether the text is. Two separate yeses, in the
        // order that keeps a family's silence meaningful.
        val required = PolicyStore(applicationContext).requiredCategories()
        if ("notifications" !in required && "notification_text" !in required) return

        val includeText = ConsentStore(applicationContext).notificationTextEnabled() &&
            ("notification_text" in required)
        val extras = notification.extras

        val payload = buildJsonObject {
            put("package", pkg)
            put("posted_at_ms", sbn.postTime)
            if (includeText) {
                (extras.getCharSequence(Notification.EXTRA_TITLE))?.let { put("title", it.toString()) }
                (extras.getCharSequence(Notification.EXTRA_TEXT))?.let { put("text", it.toString()) }
                // The category is what the server checks against the consent
                // record; without consent the same event is filed as
                // "notifications" and carries no text at all.
                put("consent_category", "notification_text")
            } else {
                put("consent_category", "notifications")
            }
        }

        val event = DeviceEvent(
            eventId = UUID.randomUUID().toString(),
            eventType = "NOTIFICATION_POSTED",
            observedAt = Instant.ofEpochMilli(sbn.postTime).toString(),
            source = "notification_listener",
            consentCategory = if (includeText) "notification_text" else "notifications",
            payload = SyncJson.parseToJsonElement(payload.toString()).let {
                it as kotlinx.serialization.json.JsonObject
            },
        )

        EventStore(applicationContext).append(event)
        Log.i(TAG, "recorded notification from $pkg (text=$includeText)")
    }

    companion object {
        private const val TAG = "PD_NOTIF"
        private const val SYSTEM_UI = "com.android.systemui"
    }
}

/**
 * The device's own mirror of the notification-text consent.
 *
 * Local because the collector must decide in microseconds whether to copy text,
 * and because the choice has to survive a network outage. The server keeps the
 * authoritative record and enforces it regardless of what this says.
 */
class ConsentStore(context: Context) {

    private val prefs = context.getSharedPreferences("consent", Context.MODE_PRIVATE)

    fun notificationTextEnabled(): Boolean = prefs.getBoolean(KEY_TEXT, false)

    fun setNotificationText(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TEXT, enabled).apply()
    }

    private companion object {
        const val KEY_TEXT = "notification_text"
    }
}
