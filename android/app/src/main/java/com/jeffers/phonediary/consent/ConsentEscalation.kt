package com.jeffers.phonediary.consent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.MainActivity
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.screens.PairedTabRequest

/**
 * The notice that says, on the phone itself, that something private is being read.
 *
 * A parent's policy can ask for screen text, message text or precise location. Each of those is
 * Class D and none of them may run without a local yes — but a yes given months ago, in a
 * settings screen, is not the same as knowing it is happening now. So while any Class D
 * collector is switched on, this notification is up, it cannot be swiped away, and it names the
 * category (R10-ADV8-02).
 *
 * It is deliberately not a dialog: a modal that a parent can trigger at will is a way to make
 * the phone unusable from another city. A permanent, visible line in the shade is the version of
 * "you are being watched" that cannot be used as a weapon and cannot be forgotten.
 */
object ConsentEscalation {
    const val CHANNEL_ID = "consent-escalation"
    const val NOTIFICATION_ID = 4207

    /** The categories whose activation is announced. */
    val ANNOUNCED: Set<String> = CollectionGate.LOCAL_CONSENT_REQUIRED

    /** The ones currently on, from the policy's requirements and this phone's opt-ins. */
    fun active(
        requiredCategories: Collection<String>,
        optedIn: Collection<String>,
    ): Set<String> = requiredCategories.filter { it in ANNOUNCED && it in optedIn }.toSet()

    /** The sentence the shade shows. Plain words, no jargon, no judgement. */
    fun sentence(active: Set<String>): String {
        if (active.isEmpty()) return ""
        val names = active.sorted().joinToString(", ") { label(it) }
        return "This phone is sharing $names with your family while it is turned on."
    }

    fun label(category: String): String =
        when (category) {
            "screen_text" -> "what is on your screen"
            CollectionGate.CATEGORY_SCREEN_SCREENSHOT -> "screenshots of your screen"
            "comms" -> "who you message and call"
            "sms_metadata" -> "when you send or receive messages"
            "sms_text" -> "your messages"
            "call_log", "call_text" -> "your call history"
            "notification_text" -> "the words in your notifications"
            "audio" -> "sound around your phone"
            "camera" -> "photos taken for a check-in"
            "location_precise" -> "your exact location"
            "file_system" -> "the details of the files on your phone"
            else -> category.replace('_', ' ')
        }

    /**
     * Shows or clears the notice.
     *
     * Called after every consent sync and after a local change, so the shade matches what the
     * collectors are actually doing. A phone whose notice is on but whose collectors are off is
     * a lie in the other direction, which is why this is a single function that does both.
     */
    fun refresh(
        context: Context,
        requiredCategories: Collection<String>,
        optedIn: Collection<String>,
    ) {
        val active = active(requiredCategories, optedIn)
        if (active.isEmpty()) {
            clear(context)
            return
        }
        ensureChannel(context)
        val open =
            PendingIntent.getActivity(
                context,
                0,
                // Opens the diary page: the notice says this phone is sharing something with
                // the family, and the diary is where what was recorded is listed. The action
                // also keeps this PendingIntent distinct from the media-capture service's
                // (same component, same request code) under FLAG_UPDATE_CURRENT.
                PairedTabRequest.openDiary(Intent(context, MainActivity::class.java)),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val notification =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle("Collection is on")
                .setContentText(sentence(active))
                .setStyle(NotificationCompat.BigTextStyle().bigText(sentence(active)))
                // Ongoing and not dismissible: this is the one notice a child must be able to
                // find by glancing at the phone, not one that can be cleared in a second.
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(open)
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
        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification) }
        recordOnce(context, active)
    }

    fun clear(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Collection notices",
                // DEFAULT, not LOW: a notice that never makes a sound is one nobody notices.
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Shown while your phone is sharing what it captures"
                setShowBadge(true)
            },
        )
    }

    /** One receipt per change, not one per refresh. */
    private fun recordOnce(
        context: Context,
        active: Set<String>,
    ) {
        val prefs = context.getSharedPreferences("consent_escalation", Context.MODE_PRIVATE)
        val fingerprint = active.sorted().joinToString(",")
        if (prefs.getString(KEY_SHOWN, null) == fingerprint) return
        prefs.edit().putString(KEY_SHOWN, fingerprint).apply()
        runCatching {
            CaptureLog.forContext(context).record(
                "CONSENT_ESCALATION_SHOWN",
                "Collection notice raised for ${active.sorted().joinToString(", ")}",
            )
        }
    }

    private const val KEY_SHOWN = "shown"
}
