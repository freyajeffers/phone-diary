package com.jeffers.phonediary.limits

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import androidx.core.app.NotificationManagerCompat

/**
 * What the guard needs switched on, and what has been switched off behind it.
 *
 * [LimitsWatchdog] used to ask one question — "are there per-app limits?" — so a family whose
 * rules were a bedtime and a pause, with no numbered limits, had a phone that never noticed
 * its accessibility service had been turned off (R10-ADV1-03). A phone is guarded when the
 * policy asks for *any* enforcement, and the two accesses that carry it — notification
 * listener and usage access — are reported separately so the notice can name the one that is
 * actually missing instead of the switch that is already on.
 */
object GuardAccess {
    /** The accesses the guard can lose one at a time. */
    enum class Access(
        val capability: String,
        val sentence: String,
    ) {
        ACCESSIBILITY("accessibility", "Time limits are switched off in Android settings"),
        NOTIFICATION_LISTENER("notification_access", "Notification access was turned off"),
        USAGE_ACCESS("usage_access", "Usage access was turned off"),
    }

    /**
     * True when this policy has anything to enforce.
     *
     * A bedtime and a focus window are enforcement just as much as a numbered limit: both put
     * the block screen on an app, and both stop working the moment the service does.
     */
    fun guardNeeded(
        hasLimits: Boolean,
        bedtime: Boolean,
        focus: Boolean,
        pauseScopeAll: Boolean,
    ): Boolean = hasLimits || bedtime || focus || pauseScopeAll

    /**
     * The accesses that are missing, in the order a person would fix them.
     *
     * A capability this policy does not use is never reported: a family that never asked for
     * notification text should not be told notification access is off.
     */
    fun revocations(
        accessibilityOn: Boolean,
        notificationAccessOn: Boolean,
        usageAccessOn: Boolean,
        needsNotificationAccess: Boolean,
        needsUsageAccess: Boolean,
    ): List<Access> =
        buildList {
            if (!accessibilityOn) add(Access.ACCESSIBILITY)
            if (needsNotificationAccess && !notificationAccessOn) add(Access.NOTIFICATION_LISTENER)
            if (needsUsageAccess && !usageAccessOn) add(Access.USAGE_ACCESS)
        }

    /** True when a notification listener is currently bound for this package. */
    fun notificationAccessOn(context: Context): Boolean =
        runCatching { NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName) }
            .getOrDefault(false)

    /** True when usage access is granted to this package. */
    fun usageAccessOn(context: Context): Boolean =
        runCatching {
            val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            ) == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
}
