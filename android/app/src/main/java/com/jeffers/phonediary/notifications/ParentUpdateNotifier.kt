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
import com.jeffers.phonediary.screens.PairedTabRequest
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

    fun ensureChannelRegistered(
        context: Context,
        managerOverride: NotificationManager? = null,
    ) {
        ensureChannel(context, managerOverride)
    }

    /** API-26-compatible entry point used by the older command application paths. */
    fun ensureChannel(
        context: Context,
        managerOverride: NotificationManager? = null,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = managerOverride ?: context.getSystemService(NotificationManager::class.java) ?: return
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

    /**
     * Posts "N minutes more on <app> today".
     *
     * @param amountMinutes minutes granted; `null` means there is no grant to describe,
     *   so nothing is posted rather than a false "0 minutes".
     * @param appPackageName the app the grant is for; defaults to this app, which is
     *   only right when the command did not name a target. Callers that have the
     *   command payload should pass it, or the notice names the wrong app.
     * @param managerOverride test seam; production resolves it from [context].
     */
    fun notifyBonusTimeApplied(
        context: Context,
        amountMinutes: Int? = null,
        appPackageName: String? = null,
        managerOverride: NotificationManager? = null,
    ): Boolean {
        ensureChannelRegistered(context, managerOverride)
        // A null amount is not a grant of zero minutes: posting "0 minutes more" would
        // be a false notice, so there is nothing to say and nothing to post.
        val minutes = amountMinutes ?: return false
        return ParentUpdateNotificationPoster.post(
            context,
            ParentUpdateMessages.bonus(
                ParentUpdateNotificationPoster.appLabel(
                    context,
                    appPackageName ?: context.packageName,
                ),
                minutes,
                ParentUpdateNotificationPoster.copy(context),
            ),
            managerOverride,
        )
    }

    /**
     * Posts "Limits are paused until <deadline>".
     *
     * @param untilMillis the clamped expiry of the pause just applied. The pinned
     *   one-argument form falls back to one hour, which is only correct for the
     *   shortest allowed pause; CommandApplier must pass the deadline it committed.
     * @param managerOverride test seam; production resolves it from [context].
     */
    fun notifyPaused(
        context: Context,
        untilMillis: Long = System.currentTimeMillis() + 60 * 60 * 1000L,
        managerOverride: NotificationManager? = null,
    ): Boolean {
        ensureChannelRegistered(context, managerOverride)
        val message =
            ParentUpdateMessages.pause(
                untilMillis = untilMillis,
                nowMillis = System.currentTimeMillis(),
                zone = ZoneId.systemDefault(),
                locale = Locale.getDefault(),
                copy = ParentUpdateNotificationPoster.copy(context),
            )
        return if (message == null) {
            // The pause is already over, so a notice from an earlier command is stale.
            ParentUpdateNotificationPoster.cancel(context, NOTIFICATION_ID_PAUSE)
            false
        } else {
            ParentUpdateNotificationPoster.post(context, message, managerOverride)
        }
    }

    fun notifyResumed(
        context: Context,
        managerOverride: NotificationManager? = null,
    ): Boolean {
        ensureChannelRegistered(context, managerOverride)
        ParentUpdateNotificationPoster.cancel(context, NOTIFICATION_ID_PAUSE)
        val copy = ParentUpdateNotificationPoster.copy(context)
        return ParentUpdateNotificationPoster.post(context, ParentUpdateMessages.resume(copy), managerOverride)
    }

    fun bonusTime(
        context: Context,
        packageName: String,
        minutes: Int,
    ): Boolean =
        ParentUpdateNotificationPoster.post(
            context,
            ParentUpdateMessages.bonus(
                ParentUpdateNotificationPoster.appLabel(context, packageName),
                minutes,
                ParentUpdateNotificationPoster.copy(context),
            ),
        )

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
                copy = ParentUpdateNotificationPoster.copy(context),
            )
        if (message == null) {
            // Nothing is paused, so a pause notice from an earlier command is stale.
            ParentUpdateNotificationPoster.cancel(context, NOTIFICATION_ID_PAUSE)
            return false
        }
        return ParentUpdateNotificationPoster.post(context, message)
    }

    fun resume(context: Context): Boolean {
        ParentUpdateNotificationPoster.cancel(context, NOTIFICATION_ID_PAUSE)
        val copy = ParentUpdateNotificationPoster.copy(context)
        return ParentUpdateNotificationPoster.post(context, ParentUpdateMessages.resume(copy))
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
        return ParentUpdateNotificationPoster.post(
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
}

private object ParentUpdateNotificationPoster {
    fun copy(context: Context): ParentUpdateCopy =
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
            deadlineTomorrow = context.getString(R.string.notification_deadline_tomorrow),
            deadlineDated = context.getString(R.string.notification_deadline_dated),
            minutes = { count -> context.resources.getQuantityString(R.plurals.notification_minutes, count, count) },
        )

    fun post(
        context: Context,
        message: ParentUpdateMessage,
        managerOverride: NotificationManager? = null,
    ): Boolean {
        val manager = managerOverride ?: context.getSystemService(NotificationManager::class.java) ?: return false
        // Injection is a test seam; the production path retains the runtime permission guard.
        if (managerOverride == null) {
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
        }
        return runCatching {
            ParentUpdateNotifier.ensureChannelRegistered(context, manager)
            val open =
                PendingIntent.getActivity(
                    context,
                    message.notificationId,
                    // A notice is about the diary, so it opens on the diary page. The action
                    // is what keeps this PendingIntent distinct from the media-capture
                    // service's (same component, same request code) under FLAG_UPDATE_CURRENT.
                    PairedTabRequest.openDiary(Intent(context, MainActivity::class.java)),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val notification =
                NotificationCompat
                    .Builder(context, ParentUpdateNotifier.CHANNEL_ID)
                    .setSmallIcon(message.iconRes)
                    .setContentTitle(message.title)
                    .setContentText(message.text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(message.detail))
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build()
            manager.notify(message.notificationId, notification)
            true
        }.onFailure { error ->
            Log.w(TAG, "could not post parent update ${message.notificationId}", error)
        }.getOrDefault(false)
    }

    fun cancel(
        context: Context,
        notificationId: Int,
    ) {
        runCatching { NotificationManagerCompat.from(context).cancel(notificationId) }
    }

    /** The name the child would use for the app, not the package name. */
    fun appLabel(
        context: Context,
        packageName: String,
    ): String =
        runCatching {
            val manager = context.packageManager
            val info = manager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            manager.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)

    private const val TAG = "PD_PARENT_UPDATES"
}
