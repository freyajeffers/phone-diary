package com.jeffers.phonediary.notifications

import android.app.Notification
import android.content.Context
import android.os.Bundle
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
    private val collectorExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "pd-notif-collector").apply { isDaemon = true }
        }

    override fun onDestroy() {
        collectorExecutor.shutdown()
        runCatching { collectorExecutor.awaitTermination(1_500L, TimeUnit.MILLISECONDS) }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        onNotificationPosted(sbn, null)
    }

    override fun onNotificationPosted(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
    ) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == applicationContext.packageName || pkg == SYSTEM_UI) return
        // An ongoing notification is state, not a message -- except for a call or a
        // conversation, where "ongoing" is exactly what an in-progress call looks like and
        // dropping it loses the only record that it happened (R9-AN-07).
        val commsOngoing = sbn.isOngoing && isCommsNotification(notification)
        if (sbn.isOngoing && !commsOngoing) return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val notificationKey = sbn.key ?: "$pkg:${sbn.id}"
        val ranking = Ranking()
        val importance =
            if (rankingMap?.getRanking(notificationKey, ranking) == true) {
                ranking.importance
            } else {
                null
            }
        val appContext = applicationContext
        runCatching {
            collectorExecutor.execute {
                runCatching {
                    processNotificationOnWorker(
                        appContext = appContext,
                        sbn = sbn,
                        notification = notification,
                        pkg = pkg,
                        notificationKey = notificationKey,
                        commsOngoing = commsOngoing,
                        importance = importance,
                    )
                }.onFailure { error -> Log.w(TAG, "failed to process notification for $pkg", error) }
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    private fun processNotificationOnWorker(
        appContext: Context,
        sbn: StatusBarNotification,
        notification: Notification,
        pkg: String,
        notificationKey: String,
        commsOngoing: Boolean,
        importance: Int?,
    ) {
        // The one switch every Class D collector reads first: a parent's emergency stop halts
        // collection here, before the policy or the notification text are looked at (R9-SM-01).
        if (!CollectionGateStore.isOpen(appContext)) return

        // Before anything is read, including the title: a family that blocked this
        // app does not get its text leaving the phone to be dropped on the server.
        // Nothing is generated that the policy does not ask for: the requirement
        // check below decides whether this notification is collected at all.
        val requiredCategoriesNow = PolicyStore(appContext).requiredCategories()
        if ("notifications" !in requiredCategoriesNow && "notification_text" !in requiredCategoriesNow) return

        if (capturePolicy.isBlocked(pkg)) return

        // The policy decides whether notifications are collected at all; the
        // consent record decides whether the text is. Two separate yeses, in the
        // order that keeps a family's silence meaningful.
        val required = requiredCategoriesNow

        val includeText =
            CollectionGate.allows("notification_text") &&
                ConsentStore(appContext).notificationTextEnabled() &&
                ("notification_text" in required)

        val extras = notification.extras

        fun text(key: String): String? = extras.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }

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
                if (importance != null) {
                    put("importance", importance)
                }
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
                    // A conversation's lines live in the style, not the flat extras: a
                    // MessagingStyle keeps its history in EXTRA_MESSAGES and an InboxStyle
                    // its lines in EXTRA_TEXT_LINES, so a chat read only through
                    // EXTRA_TEXT was one line of a conversation (R9-AN-07).
                    textLines(Notification.EXTRA_MESSAGES, extras)?.let { put("messages", it) }
                    textLines(Notification.EXTRA_TEXT_LINES, extras)?.let { put("text_lines", it) }
                    put("consent_category", "notification_text")
                } else {
                    put("consent_category", "notifications")
                }
                // Metadata only (no text): which kind of comms notification this was, so
                // an ongoing call is still a record when the child has not consented to
                // text. Same rate limit as every other metadata field.
                if (commsOngoing) put("comms_category", notification.category)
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

        EventStore(appContext).appendOrReplace(notificationKey, event)
        Log.i(TAG, "recorded $pkg key=$notificationKey text=$includeText hash=$hash")
    }

    companion object {
        private const val TAG = "PD_NOTIF"
        private const val SYSTEM_UI = "com.android.systemui"

        /**
         * True for a notification that is part of a call or a conversation.
         *
         * The platform marks these `CATEGORY_CALL` / `CATEGORY_MESSAGE`, and a messaging app
         * may also answer with a `MessagingStyle` without a category, so both are read. This
         * is the one test that lets an *ongoing* notification through: an ongoing call is
         * exactly the case where the notification is the only record.
         */
        internal fun isCommsNotification(notification: Notification): Boolean {
            val category = notification.category
            if (category == Notification.CATEGORY_CALL || category == Notification.CATEGORY_MESSAGE) return true
            return notification.extras.containsKey(Notification.EXTRA_MESSAGES)
        }

        /**
         * The styled lines of a conversation notification, as one string, or null.
         *
         * `EXTRA_MESSAGES` is a `Bundle[]` (or a `Parcelable[]` of them) of
         * `MessagingStyle.Message` bundles; `EXTRA_TEXT_LINES` is a `CharSequence[]` from
         * `InboxStyle`. Both are read defensively: an app can put anything in an extra, and
         * a notification from an untrusted app must not crash the listener.
         */
        internal fun textLines(
            key: String,
            extras: Bundle,
        ): String? {
            val raw: List<*> =
                runCatching { extras.getParcelableArray(key, Bundle::class.java)?.toList() }.getOrNull()
                    ?: runCatching { extras.getCharSequenceArray(key)?.toList() }.getOrNull()
                    ?: runCatching { extras.getCharSequenceArrayList(key) }.getOrNull()
                    ?: runCatching { extras.getStringArrayList(key) }.getOrNull()
                    ?: runCatching { extras.getCharSequence(key)?.let(::listOf) }.getOrNull()
                    ?: return null
            val lines =
                raw
                    .mapNotNull { item -> styledLine(item) }
                    .filter { it.isNotBlank() }
            return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }

        private fun styledLine(item: Any?): String? =
            when (item) {
                // MessagingStyle.Message parcelled as a Bundle: text lives under "text".
                is Bundle -> item.getCharSequence("text")?.toString()
                is CharSequence -> item.toString()
                else -> null
            }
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
