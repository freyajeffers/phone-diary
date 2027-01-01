package com.jeffers.phonediary.data

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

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
    fun hasAccess(): Boolean = hasAccess(context)

    /**
     * @param now the instant this pass reports on; injectable so a test does not depend
     *        on the clock. The day is derived from *this* instant, not from "today".
     * @param zone the device's zone — "today" is the child's day, not UTC's.
     */
    fun todayBuckets(
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<UsageBucket> = collectToday(now, zone).buckets

    /**
     * [todayBuckets] with the cap's cost: how many packages did not fit.
     *
     * The sync envelope sends the count so a capped day is not read as a complete one
     * (R9-AN-07); the guard and the UI want only the buckets and call [todayBuckets].
     */
    fun collectToday(
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): CappedUsage {
        // An emergency stop halts usage collection before the usage service is queried (R9-SM-01).
        if (!CollectionGateStore.isOpen(context)) return CappedUsage(emptyList(), 0)
        if (!hasAccess()) return CappedUsage(emptyList(), 0)

        val bounds = UsageWindow.of(now, zone)
        val manager =
            context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return CappedUsage(emptyList(), 0)

        // Transitions rather than pre-summed buckets: `queryUsageStats(INTERVAL_DAILY, …)`
        // rounds its answer outwards to an interval boundary of the platform's choosing,
        // so its total can include time from before the local midnight it is filed under.
        // The events are the same source, unsummarised, and [UsageWindow] clamps them.
        val events =
            runCatching { foregroundEvents(manager, bounds) }.getOrNull()
                ?: return CappedUsage(emptyList(), 0)

        return UsageWindow
            .foregroundMillis(events, bounds)
            .map { (packageName, millis) ->
                UsageBucket(
                    localDate = bounds.localDate,
                    timezone = zone.id,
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
            .let(::capToLimit)
    }

    /**
     * Android's half: replay the window's foreground transitions for [UsageWindow].
     *
     * Only two event types bound a span — resumed starts one, paused or stopped ends
     * one — and everything else in the stream (notifications, shortcuts) is not time
     * spent in front of an app.
     */
    private fun foregroundEvents(
        manager: UsageStatsManager,
        bounds: UsageWindow.Bounds,
    ): List<UsageWindow.Event> {
        val replay =
            manager.queryEvents(
                bounds.startMillis - UsageWindow.LOOKBACK_MILLIS,
                bounds.endMillis,
            ) ?: return emptyList()
        val event = UsageEvents.Event()
        val events = ArrayList<UsageWindow.Event>()
        while (replay.hasNextEvent()) {
            replay.getNextEvent(event)
            val kind =
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> UsageWindow.Kind.RESUMED
                    UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED ->
                        UsageWindow.Kind.PAUSED
                    else -> continue
                }
            val packageName = event.packageName ?: continue
            events += UsageWindow.Event(packageName, event.timeStamp, kind)
        }
        return events
    }

    fun todayIsoDate(zone: ZoneId = ZoneId.systemDefault()): String = LocalDate.now(zone).toString()

    fun nowIsoInstant(): String = Instant.now().toString()

    /** The capped buckets, and how many packages the cap left out. */
    data class CappedUsage(
        val buckets: List<UsageBucket>,
        val truncatedPackageCount: Int,
    )

    companion object {
        /** True when usage access (`PACKAGE_USAGE_STATS`) is granted to this package. */
        fun hasAccess(context: Context): Boolean =
            runCatching {
                val appOps =
                    context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                        ?: return false
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName,
                ) == AppOpsManager.MODE_ALLOWED
            }.getOrDefault(false)

        /**
         * Applies the envelope's bucket cap and reports what it cost (R9-AN-07).
         *
         * The cap is the server's (§16.4), so it cannot be raised here. What it may not do
         * is drop buckets silently: a family with more apps in use than the cap would read
         * a day that looks complete. The count is what the sync envelope carries, and
         * `[0]` is always the busiest app because the caller sorted by foreground time.
         */
        fun capToLimit(
            buckets: List<UsageBucket>,
            limit: Int = SyncLimits.MAX_USAGE_BUCKETS,
        ): CappedUsage =
            CappedUsage(
                buckets = buckets.take(limit),
                truncatedPackageCount = (buckets.size - limit).coerceAtLeast(0),
            )
    }
}
