package com.jeffers.phonediary.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.MainActivity
import com.jeffers.phonediary.ui.R
import java.time.ZoneId
import java.util.Locale

/**
 * Tells the child, on the phone itself, when a parent changes something: extra time
 * granted, limits paused, or the pause ended.
 *
 * Kept apart from the guard's own notice
 * ([com.jeffers.phonediary.limits.LimitsWatchdog]) because these are messages from a
 * person, not reports on the phone's health. They are dismissible, they never
 * repeat, and a family can silence them without silencing the watchdog that says
 * nothing is being enforced.
 *
 * Posting is best-effort by contract. A notice is a courtesy: a phone that cannot
 * post one — permission denied, notifications switched off, an OEM that drops the
 * call — must still apply and acknowledge the command it just received.
 */
object ParentUpdateNotifier {
    const val CHANNEL_ID = "pd_parent_updates"

    /** Stable per kind, so a second grant replaces the first notice instead of stacking. */
    internal const val NOTIFICATION_ID_BONUS = 4201
    internal const val NOTIFICATION_ID_PAUSE = 4202
    internal const val NOTIFICATION_ID_RESUME = 4203
    internal const val NOTIFICATION_ID_RULES = 4204

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_parent_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.notification_parent_channel_description)
            },
        )
    }

    fun bonusTime(
        context: Context,
        packageName: String,
        minutes: Int,
    ): Boolean = post(context, ParentUpdateMessages.bonus(appLabel(context, packageName), minutes, copy(context)))

    fun pause(
        context: Context,
        untilMillis: Long,
    ): Boolean {
        val message =
            ParentUpdateMessages.pause(
                untilMillis = untilMillis,
                nowMillis = System.currentTimeMillis(),
                zone = ZoneId.systemDefault(),
                locale = Locale.getDefault(),
                copy = copy(context),
            )
        if (message == null) {
            // Nothing is paused, so a pause notice from an earlier command is stale.
            cancel(context, NOTIFICATION_ID_PAUSE)
            return false
        }
        return post(context, message)
    }

    fun resume(context: Context): Boolean {
        cancel(context, NOTIFICATION_ID_PAUSE)
        return post(context, ParentUpdateMessages.resume(copy(context)))
    }

    /**
     * One calm notice when the signed policy changed.
     *
     * The first sentence is the notification's text and the whole list is its expanded
     * body, so a child tapping it reads every change rather than the one that happened to
     * fit. An unchanged policy — or a first policy, whose summary is a single "the family's
     * rules are now on this phone" — is posted too: on a fresh pairing the child has just
     * been handed a managed phone, and the sentence is the explanation.
     */
    fun rulesChanged(
        context: Context,
        sentences: List<String>,
    ): Boolean {
        if (sentences.isEmpty()) return false
        return post(
            context,
            ParentUpdateMessage(
                notificationId = NOTIFICATION_ID_RULES,
                title = context.getString(R.string.notification_rules_title),
                text = sentences.first(),
                detail = sentences.joinToString(" "),
                iconRes = com.jeffers.phonediary.ui.R.drawable.ic_stat_limit,
            ),
        )
    }

    /**
     * The words, from resources.
     *
     * Resolved per post rather than cached: a parent can change the phone's language
     * while the app is running, and nine lookups are cheaper than a cache that can be
     * stale.
     */
    private fun copy(context: Context): ParentUpdateCopy =
        ParentUpdateCopy(
            bonusTitle = context.getString(R.string.notification_bonus_title),
            bonusText = context.getString(R.string.notification_bonus_text),
            bonusDetail = context.getString(R.string.notification_bonus_detail),
            pauseTitle = context.getString(R.string.notification_pause_title),
            pauseText = context.getString(R.string.notification_pause_text),
            pauseDetail = context.getString(R.string.notification_pause_detail),
            resumeTitle = context.getString(R.string.notification_resume_title),
            resumeText = context.getString(R.string.notification_resume_text),
            resumeDetail = context.getString(R.string.notification_resume_detail),
            // The deadline words and the plural are the kit's copy too, resolved from the
            // same R: a string and the count form beside it must come from one catalog.
            deadlineTomorrow = context.getString(R.string.notification_deadline_tomorrow),
            deadlineDated = context.getString(R.string.notification_deadline_dated),
            // A plural is selected, not substituted: see ParentUpdateCopy.minutes.
            minutes = { count -> context.resources.getQuantityString(R.plurals.notification_minutes, count, count) },
        )

    private fun post(
        context: Context,
        message: ParentUpdateMessage,
    ): Boolean {
        // Declared in this function rather than a helper because lint's permission
        // analysis does not follow the check across a call.
        val allowed =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                NotificationManagerCompat.from(context).areNotificationsEnabled()
            }
        if (!allowed) return false
        return runCatching {
            ensureChannel(context)
            val open =
                PendingIntent.getActivity(
                    context,
                    message.notificationId,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val notification =
                NotificationCompat
                    .Builder(context, CHANNEL_ID)
                    .setSmallIcon(message.iconRes)
                    .setContentTitle(message.title)
                    .setContentText(message.text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(message.detail))
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build()
            NotificationManagerCompat.from(context).notify(message.notificationId, notification)
            true
        }.onFailure { error ->
            Log.w(TAG, "could not post parent update ${message.notificationId}", error)
        }.getOrDefault(false)
    }

    private fun cancel(
        context: Context,
        notificationId: Int,
    ) {
        runCatching { NotificationManagerCompat.from(context).cancel(notificationId) }
    }

    /** The name the child would use for the app, not the package name. */
    private fun appLabel(
        context: Context,
        packageName: String,
    ): String =
        runCatching {
            val manager = context.packageManager
            manager.getApplicationLabel(manager.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault(packageName)

    private const val TAG = "PD_PARENT_UPDATES"
}
