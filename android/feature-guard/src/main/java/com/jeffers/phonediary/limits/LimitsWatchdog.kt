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
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PauseScope
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.DeviceOwner
import com.jeffers.phonediary.ui.R
import kotlinx.serialization.json.buildJsonObject
import java.time.Instant
import java.util.UUID

@Suppress("TooManyFunctions")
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
        val snapshot = loadPolicySnapshot(context)
        return pausedFromSnapshot(context, snapshot)
    }

    /**
     * The decision, without Android around it.
     *
     * Two conditions, both of which can be wrong: a policy with nothing to enforce is not
     * "paused" (there is nothing to apply), and a phone whose service is on is not either.
     * Kept pure because a watchdog that cried wolf on every phone without a policy would teach
     * a family to ignore the one notice that matters — and because a policy whose only rule is
     * a bedtime *is* enforcement, which the old limits-only test got wrong (R10-ADV1-03).
     */
    fun pausedFrom(
        guardNeeded: Boolean,
        services: String?,
        master: Int,
    ): Boolean = guardNeeded && !AccessibilityState.isOn(services, master)

    /**
     * The accesses this policy needs that are switched off right now.
     *
     * Separate from [paused] because they fail silently: a suspended app still blocks, an
     * unscraped screen still looks like a diary with gaps, and the only way a family learns
     * is a receipt that names the toggle (R10-ADV1-03).
     */
    fun revocations(context: Context): List<GuardAccess.Access> =
        revocationsFromSnapshot(
            context,
            loadPolicySnapshot(context),
        )

    private fun pausedFromSnapshot(
        context: Context,
        snapshot: WatchdogPolicySnapshot,
    ): Boolean {
        val resolver = context.contentResolver
        return pausedFrom(
            guardNeeded = snapshot.guardNeeded,
            services =
                Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ),
            master = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0),
        )
    }

    private fun revocationsFromSnapshot(
        context: Context,
        snapshot: WatchdogPolicySnapshot,
    ): List<GuardAccess.Access> {
        val resolver = context.contentResolver
        val accessibilityOn =
            AccessibilityState.isOn(
                Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0),
            )
        return GuardAccess.revocations(
            accessibilityOn = accessibilityOn,
            notificationAccessOn = GuardAccess.notificationAccessOn(context),
            usageAccessOn = GuardAccess.usageAccessOn(context),
            needsNotificationAccess = snapshot.requiredCategories.any { it.startsWith("notification") },
            needsUsageAccess = "usage" in snapshot.requiredCategories || snapshot.policy?.quarantine?.enabled != false,
        )
    }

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
        val snapshot = loadPolicySnapshot(context)
        // A Device Owner may put the switch back; a normal install may only report. The
        // attempt happens before the notice, so a phone that re-arms itself does not flash
        // "paused" on the way to being fine.
        DeviceOwner.rearmIfNeeded(context, guardOn = !pausedFromSnapshot(context, snapshot))

        val off = pausedFromSnapshot(context, snapshot)
        recordTransition(context, off)
        // The two accesses that go quiet rather than showing a block screen. Recorded once per
        // change, not once per refresh, so the diary gets one entry per revocation instead of a
        // line every fifteen minutes.
        recordRevocations(context, snapshot)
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

    /**
     * One receipt per newly-revoked access.
     *
     * The set is kept as a fingerprint string rather than a boolean per access: a phone whose
     * notification access is turned off and back on must produce a second entry, and a phone
     * that is simply still off must not produce one every fifteen minutes.
     */
    private fun recordRevocations(
        context: Context,
        snapshot: WatchdogPolicySnapshot,
    ) {
        val revoked = revocationsFromSnapshot(context, snapshot).filter { it != GuardAccess.Access.ACCESSIBILITY }
        val fingerprint = revoked.joinToString(",") { it.capability }
        val prefs = context.getSharedPreferences("limits_watch", Context.MODE_PRIVATE)
        if (prefs.getString(KEY_REVOKED, null) == fingerprint) return
        prefs.edit().putString(KEY_REVOKED, fingerprint).apply()
        revoked.forEach { access ->
            runCatching {
                val stamp = Instant.now().toString()
                EventStore(context.applicationContext).append(
                    DeviceEvent(
                        eventId = UUID.randomUUID().toString(),
                        eventType = "COLLECTION_ACCESS_REVOKED",
                        observedAt = stamp,
                        recordedAt = stamp,
                        payload =
                            buildJsonObject {
                                put("capability", kotlinx.serialization.json.JsonPrimitive(access.capability))
                            },
                    ),
                )
            }
        }
    }

    private const val KEY_REVOKED = "last_revoked"

    fun clear(context: Context) {
        runCatching {
            NotificationManagerCompat
                .from(context)
                .cancel(NOTIFICATION_ID)
        }
    }
}

private data class WatchdogPolicySnapshot(
    val policy: ManagedDevicePolicy?,
    val guardNeeded: Boolean,
    val requiredCategories: Set<String>,
)

/**
 * Loads the signed policy once and extracts every field the watchdog needs.
 *
 * File-level rather than a member so the watchdog keeps its budget of members for the work it
 * does; hoisting the single SQLCipher read avoids eight redundant decryptions per refresh.
 */
private fun loadPolicySnapshot(context: Context): WatchdogPolicySnapshot {
    val body = runCatching { PolicyStore(context).load()?.body }.getOrNull()
    val policy = body?.let { runCatching { ManagedDevicePolicy.fromBody(it) }.getOrNull() }
    val hasLimits = PolicyStore.rulesFromBody(body).values.any { it != Int.MAX_VALUE }
    val pauseScopeAll = PolicyStore.pauseScopeFromBody(body) == PauseScope.ALL
    val guardNeeded =
        GuardAccess.guardNeeded(
            hasLimits = hasLimits,
            bedtime = policy?.bedtime != null,
            focus = policy?.focusLockTask == true || policy?.focusSchedule != null,
            pauseScopeAll = pauseScopeAll,
        )
    return WatchdogPolicySnapshot(
        policy = policy,
        guardNeeded = guardNeeded,
        requiredCategories = PolicyStore.requiredCategoriesFromBody(body),
    )
}
