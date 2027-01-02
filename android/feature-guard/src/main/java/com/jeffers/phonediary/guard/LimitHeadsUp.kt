package com.jeffers.phonediary.guard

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
import com.jeffers.phonediary.ui.R

/**
 * The one quiet warning a child gets before an app's time runs out.
 *
 * A limit that closes an app without notice reads as a crash, and a child who thinks the
 * phone is broken learns to work around it instead of understanding it. Five minutes is
 * chosen so there is time to finish a level or send a message, not to start something new.
 *
 * Calm is a requirement, not a tone of voice: the notice is silent (no sound, no
 * vibration), it never repeats, and it says what is about to happen and what a parent can
 * do about it. "At most one per app per day" is enforced against the same day the usage
 * ledger is counting into, so moving the phone's clock cannot buy a second warning, and a
 * grant that lifts the budget again does not earn another one either — the promise is one
 * heads-up per app per day, and the shade keeps it.
 *
 * Posting is best-effort by contract, like every other notice in this app: a phone that
 * cannot post (permission denied, notifications off, an OEM that drops the call) still
 * blocks the app at the limit, and the mark is only spent once a notice actually posted.
 */
object LimitHeadsUp {
    const val CHANNEL_ID = "pd_limit_heads_up"

    /** Five minutes of runway: enough to finish a thought, not enough to start one. */
    const val THRESHOLD_SECONDS = 300

    /** Above [ParentUpdateNotifier]'s 4201-4203, so a grant cannot replace a warning. */
    const val NOTIFICATION_ID_BASE = 4300

    /** What the guard should do about one app right now. */
    enum class Action { POST, CANCEL, NONE }

    /** What has already happened today for one app. */
    enum class NoticeState { NONE, POSTED, DONE }

    /**
     * The rule, without Android around it.
     *
     * @param remainingSeconds the effective budget minus today's usage, or `null` when this
     *   app has no budget to run out of (no rule, or a pause that already closed it).
     * @param state what this app's notice has already done today.
     */
    fun decide(
        remainingSeconds: Int?,
        state: NoticeState,
    ): Action =
        when {
            // No countdown, or one that has already reached zero: the block screen is the
            // message now, and a stale "5 minutes left" would contradict it.
            remainingSeconds == null || remainingSeconds <= 0 ->
                if (state == NoticeState.POSTED) Action.CANCEL else Action.NONE
            // Inside the window: post once, then stay quiet for the rest of the day.
            remainingSeconds <= THRESHOLD_SECONDS ->
                if (state == NoticeState.NONE) Action.POST else Action.NONE
            else -> if (state == NoticeState.POSTED) Action.CANCEL else Action.NONE
        }

    /**
     * Applies [decide] for one app, posting, retiring, or doing nothing.
     *
     * @param day the usage day the ledger is counting into, so the notice is spent against
     *   the same day as the seconds it describes.
     */
    fun reconsider(
        context: Context,
        packageName: String,
        remainingSeconds: Int?,
        day: String,
    ): Action {
        val state = HeadsUpState(context)
        val action = decide(remainingSeconds, state.get(packageName, day))
        when (action) {
            Action.POST -> {
                if (post(context, packageName, remainingSeconds ?: THRESHOLD_SECONDS)) {
                    state.put(packageName, day, NoticeState.POSTED)
                }
            }
            Action.CANCEL -> {
                cancel(context, packageName)
                // DONE, not NONE: a grant can raise the budget again, and the day's one
                // warning must not come back when it falls.
                state.put(packageName, day, NoticeState.DONE)
            }
            Action.NONE -> Unit
        }
        return action
    }

    /** The words, built from how much time is left so a test can read what the child reads. */
    fun message(
        appName: String,
        remainingSeconds: Int,
    ): LimitHeadsUpMessage {
        // Rounded up: 61 seconds left is "2 minutes", because "1 minute" is a promise the
        // phone breaks a second later.
        val left = minutesText((remainingSeconds.coerceAtLeast(1) + 59) / 60)
        return LimitHeadsUpMessage(
            title = "$left left on $appName",
            text = "It closes when the time runs out. A parent can add more.",
            detail =
                "$appName has $left left today. When it runs out the app closes until " +
                    "tomorrow, or a parent adds time from the family page.",
        )
    }

    private fun post(
        context: Context,
        packageName: String,
        remainingSeconds: Int,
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
            val label =
                runCatching {
                    val manager = context.packageManager
                    val info = manager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
                    manager.getApplicationLabel(info).toString()
                }.getOrDefault(packageName)
            val message = message(label, remainingSeconds)
            val id = notificationId(packageName)
            // The app's launcher activity, resolved rather than named: this module sits
            // below the screen it would have to import.
            val open =
                context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    PendingIntent.getActivity(
                        context,
                        id,
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                }
            val notification =
                NotificationCompat
                    .Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_limit)
                    .setContentTitle(message.title)
                    .setContentText(message.text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(message.detail))
                    // Silent: a warning that sounds like an alarm turns a courtesy into a
                    // punishment, and the child stops reading either.
                    .setSilent(true)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build()
            NotificationManagerCompat.from(context).notify(id, notification)
            true
        }.onFailure { error ->
            Log.w(TAG, "could not post the limit heads-up for $packageName", error)
        }.getOrDefault(false)
    }

    private fun cancel(
        context: Context,
        packageName: String,
    ) {
        runCatching { NotificationManagerCompat.from(context).cancel(notificationId(packageName)) }
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Time limits",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "A quiet warning five minutes before an app's time is up."
            },
        )
    }

    /** Stable per package, so one app's warning can never replace another's. */
    private fun notificationId(packageName: String): Int = NOTIFICATION_ID_BASE + (packageName.hashCode() and 0x3FF)

    private const val TAG = "PD_LIMIT_HEADS_UP"
}

/** The notice as a value: every string a child reads, without Android to read it through. */
data class LimitHeadsUpMessage(
    val title: String,
    val text: String,
    val detail: String,
)

/**
 * Which day's notice has already been spent, per app.
 *
 * Kept apart from the ledger because it is not usage: it is a record of a promise made, and
 * it is the reason the same app cannot be warned twice in a day. The stored form carries
 * the day it belongs to, so a mark left by yesterday — or by a phone whose date was moved
 * back — cannot pass for today's.
 */
class HeadsUpState(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("limit_heads_up", Context.MODE_PRIVATE)

    fun get(
        packageName: String,
        day: String,
    ): LimitHeadsUp.NoticeState = decode(prefs.getString(packageName, null), day)

    fun put(
        packageName: String,
        day: String,
        state: LimitHeadsUp.NoticeState,
    ) {
        // Marks from another day are already spent and would grow without bound.
        val editor = prefs.edit()
        prefs.all
            .filterValues { value -> (value as? String)?.substringBefore(SEPARATOR) != day }
            .keys
            .forEach(editor::remove)
        editor.putString(packageName, encode(day, state)).apply()
    }

    companion object {
        private const val SEPARATOR = "|"

        fun decode(
            stored: String?,
            day: String,
        ): LimitHeadsUp.NoticeState {
            if (stored == null) return LimitHeadsUp.NoticeState.NONE
            if (stored.substringBefore(SEPARATOR) != day) return LimitHeadsUp.NoticeState.NONE
            return runCatching {
                LimitHeadsUp.NoticeState.valueOf(stored.substringAfter(SEPARATOR))
            }.getOrDefault(LimitHeadsUp.NoticeState.NONE)
        }

        fun encode(
            day: String,
            state: LimitHeadsUp.NoticeState,
        ): String = "$day$SEPARATOR$state"
    }
}
