package com.jeffers.phonediary.notifications

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.jeffers.phonediary.data.CaptureBlocklist
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.SyncJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/**
 * Records notifications with their identifying metadata, and the text only when
 * the child has consented.
 *
 * De-duplication is by `notification_key`, the platform's own identity for a
 * notification: a messaging app updates one notification many times as messages
 * arrive, and recording each update as a separate event would turn a
 * conversation into a flood. An update replaces the queued copy of the same
 * notification if it has not been uploaded yet; after upload it becomes a new
 * event carrying the same key, so the portal can group and show the latest.
 *
 * Group summaries are skipped because they carry no content of their own — the
 * notifications they summarise are recorded individually.
 *
 * Never captured: our own notifications, ongoing/foreground-service
 * notifications (state, not messages), group summaries, system UI, and any app a
 * parent has blocked — a block is applied before a single field is read, not after
 * the event reaches the server.
 */
class NotificationCollector : NotificationListenerService() {
    private val capturePolicy by lazy { CaptureBlocklist(applicationContext) }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        // The one switch every Class D collector reads first: a parent's emergency stop halts
        // collection here, before the policy or the notification text are looked at (R9-SM-01).
        if (!CollectionGateStore.isOpen(applicationContext)) return

        if (pkg == applicationContext.packageName || pkg == SYSTEM_UI) return
        if (sbn.isOngoing) return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        // Before anything is read, including the title: a family that blocked this
        // app does not get its text leaving the phone to be dropped on the server.
        // Nothing is generated that the policy does not ask for: the requirement
        // check below decides whether this notification is collected at all.
        val requiredCategoriesNow = PolicyStore(applicationContext).requiredCategories()
        if ("notifications" !in requiredCategoriesNow && "notification_text" !in requiredCategoriesNow) return

        if (capturePolicy.isBlocked(pkg)) return

        // The policy decides whether notifications are collected at all; the
        // consent record decides whether the text is. Two separate yeses, in the
        // order that keeps a family's silence meaningful.
        val required = requiredCategoriesNow

        val includeText =
            CollectionGate.allows("notification_text") &&
                ConsentStore(applicationContext).notificationTextEnabled() &&
                ("notification_text" in required)

        val extras = notification.extras

        fun text(key: String): String? = extras.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }

        val notificationKey = sbn.key ?: "$pkg:${sbn.id}"

        val payload =
            buildJsonObject {
                // Identity and shape — captured regardless of text consent, because
                // these are what let the portal group and order without reading
                // anything the child said.
                put("package", pkg)
                put("notification_key", notificationKey)
                put("group_key", sbn.groupKey ?: notification.group)
                put("id", sbn.id)
                put("tag", sbn.tag)
                put("posted_at_ms", sbn.postTime)
                put("when_ms", notification.`when`)
                put("category", notification.category)
                put("channel_id", notification.channelId)
                put("priority", notification.priority)
                put("visibility", notification.visibility)
                put("number", notification.number)
                put("is_ongoing", sbn.isOngoing)
                put("is_clearable", sbn.isClearable)
                put("actions", notification.actions?.size ?: 0)

                if (includeText) {
                    text(Notification.EXTRA_TITLE)?.let { put("title", it) }
                    text(Notification.EXTRA_TEXT)?.let { put("text", it) }
                    text(Notification.EXTRA_BIG_TEXT)?.let { put("big_text", it) }
                    text(Notification.EXTRA_SUB_TEXT)?.let { put("sub_text", it) }
                    put("consent_category", "notification_text")
                } else {
                    put("consent_category", "notifications")
                }
            }

        // A short content hash makes "did this actually change?" answerable, so
        // an unchanged re-post does not churn the record.
        val hash =
            MessageDigest
                .getInstance("SHA-256")
                .digest(payload.toString().toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(16)

        val event =
            DeviceEvent(
                eventId = UUID.randomUUID().toString(),
                eventType = "NOTIFICATION_POSTED",
                observedAt = Instant.ofEpochMilli(sbn.postTime).toString(),
                source = "notification_listener",
                consentCategory = if (includeText) "notification_text" else "notifications",
                payload =
                    SyncJson.parseToJsonElement(
                        buildJsonObject {
                            payload.forEach { (k, v) -> put(k, v) }
                            put("content_hash", hash)
                        }.toString(),
                    ) as JsonObject,
            )

        EventStore(applicationContext).appendOrReplace(notificationKey, event)
        Log.i(TAG, "recorded $pkg key=$notificationKey text=$includeText hash=$hash")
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
 *
 * Both per-category switches resolve through
 * [com.jeffers.phonediary.consent.ConsentPreferences] as well: this used to be a second store
 * with its own keys, which is how a category could read as "opted in" on one screen and "off"
 * to the collector that mattered. The old key is still honoured on read, so a phone that
 * opted in before this change does not silently stop collecting.
 */
class ConsentStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("consent", Context.MODE_PRIVATE)
    private val categories =
        com.jeffers.phonediary.consent
            .ConsentPreferences(context)

    fun notificationTextEnabled(): Boolean {
        val local = prefs.getBoolean(KEY_TEXT, false)
        return local || categories.categoryOptedIn("notification_text")
    }

    fun enableNotificationText() {
        prefs.edit().putBoolean(KEY_TEXT, true).apply()
        categories.setCategoryOptedIn("notification_text", source = "settings")
    }

    /**
     * Exact coordinates are a separate yes from "location" — a family may want to
     * know the neighbourhood and not the house.
     */
    fun locationPreciseEnabled(): Boolean {
        val local = prefs.getBoolean(KEY_LOCATION, false)
        return local || categories.categoryOptedIn("location_precise")
    }

    fun enableLocationPrecise() {
        prefs.edit().putBoolean(KEY_LOCATION, true).apply()
        categories.setCategoryOptedIn("location_precise", source = "settings")
    }

    /** Withdraws a category on this phone, immediately, whatever the server row says. */
    fun revoke(category: String) {
        prefs
            .edit()
            .apply {
                when (category) {
                    "notification_text" -> putBoolean(KEY_TEXT, false)
                    "location_precise" -> putBoolean(KEY_LOCATION, false)
                }
            }.apply()
        categories.setCategoryOptedIn(category, optedIn = false, source = "revoked on the phone")
    }

    private companion object {
        const val KEY_TEXT = "notification_text"
        const val KEY_LOCATION = "location_precise"
    }
}
