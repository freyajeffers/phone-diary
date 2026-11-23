package com.jeffers.phonediary.data

import android.app.AppOpsManager
import android.app.usage.UsageStats
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

/**
 * Today's foreground time, read from the platform's own usage store.
 *
 * `UsageStatsManager` is the only supported way to see app usage, and it needs
 * the `PACKAGE_USAGE_STATS` appop that the user grants in Settings. That grant
 * is the consent boundary: with it revoked, [hasAccess] is false and this
 * returns nothing rather than guessing.
 *
 * Package names are sent as-is. The server stores them opaquely; matching them
 * to display names is a portal concern, and a device that uploaded "friendly"
 * names would be uploading something it invented.
 */
class UsageCollector(
    private val context: Context,
) {
    fun hasAccess(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode =
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * @param now epoch millis; injectable so a test does not depend on the clock.
     * @param zone the device's zone — "today" is the child's day, not UTC's.
     */
    fun todayBuckets(
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<UsageBucket> {
        if (!hasAccess()) return emptyList()

        val startOfDay =
            LocalDate
                .now(zone)
                .atStartOfDay(zone)
                .toInstant()
                .toEpochMilli()
        val manager =
            context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return emptyList()

        // DAILY rather than BEST: BEST guesses an interval that may not line up
        // with the child's local day, which is exactly the boundary that matters.
        val stats: List<UsageStats> =
            runCatching {
                manager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, startOfDay, now)?.toList()
            }.getOrNull() ?: return emptyList()

        return stats
            .filter { it.packageName != null && it.totalTimeInForeground > 0 }
            .groupBy { it.packageName }
            .map { (packageName, entries) ->
                val millis = entries.sumOf { it.totalTimeInForeground }
                UsageBucket(
                    localDate = LocalDate.now(zone).toString(),
                    timezone = TimeZone.getDefault().id,
                    packageName = packageName,
                    // Category mapping is deliberately absent: a wrong category is
                    // worse than none, and the portal can group by package.
                    category = null,
                    foregroundSeconds = (millis / 1000).toInt(),
                    source = "usage_stats",
                    // A day that is still running is by definition incomplete.
                    completeness = "partial",
                )
            }.filter { it.foregroundSeconds > 0 }
            .sortedByDescending { it.foregroundSeconds }
            .take(SyncLimits.MAX_USAGE_BUCKETS)
    }

    fun todayIsoDate(zone: ZoneId = ZoneId.systemDefault()): String = LocalDate.now(zone).toString()

    fun nowIsoInstant(): String = Instant.now().toString()
}
