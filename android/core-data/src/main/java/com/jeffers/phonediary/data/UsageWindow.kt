package com.jeffers.phonediary.data

import java.time.Instant
import java.time.ZoneId

/**
 * What "today" means for one sync pass, and how much of it each app was in front.
 *
 * Two things were wrong with asking the platform for a daily total. The day's start
 * was derived from the wall clock rather than from the instant being reported, so a
 * pass that named a time derived its date from a different one. And
 * `queryUsageStats(INTERVAL_DAILY, …)` answers with whole interval buckets, rounded
 * outwards to a boundary the platform chose — so a package's total could include time
 * from before the local midnight it was being filed under, and a child's "today" showed
 * minutes that had already been counted yesterday.
 *
 * The window is therefore computed here, from the instant and zone the caller names,
 * and foreground time is accumulated from the platform's own transitions instead of
 * its pre-summed buckets: a resume starts a span, a pause or stop ends it, and both are
 * clamped to `[startOfDay, now]`. Pure, so the daylight-saving boundaries can be tested
 * without a device.
 */
object UsageWindow {
    /** A foreground transition as the platform reports it. */
    enum class Kind { RESUMED, PAUSED }

    /**
     * One transition, at the millisecond the platform stamped it.
     *
     * @param packageName the app the transition belongs to.
     * @param atMillis epoch millis, as `UsageEvents.Event.timeStamp` reports it.
     */
    data class Event(
        val packageName: String,
        val atMillis: Long,
        val kind: Kind,
    )

    /** The half-open window a pass reports on: `[startMillis, endMillis]`. */
    data class Bounds(
        val startMillis: Long,
        val endMillis: Long,
        val localDate: String,
    )

    /**
     * The local day containing [now], as one bounded window.
     *
     * `atStartOfDay(zone)` rather than `atTime(0, 0)` because a zone can skip midnight
     * on a daylight-saving switch: the day still starts, at the first instant that
     * exists, and asking for 00:00 there either throws or invents a wall time.
     *
     * The window reaches back past midnight by [LOOKBACK_MILLIS]. A foreground session
     * that began before midnight and was still running after it has no resume inside
     * today, so a window starting exactly at midnight saw only its pause and credited
     * the app nothing: a child who used an app from 23:30 to 00:10 had that ten minutes
     * after midnight dropped from their day. The extra events are clamped by
     * [foregroundMillis] to the day itself, so the lookback can only restore a span that
     * crosses the boundary, never count yesterday's time as today's (R9-AN-07).
     */
    fun of(
        now: Instant,
        zone: ZoneId,
    ): Bounds {
        val firstMoment = now.atZone(zone).toLocalDate().atStartOfDay(zone)
        return Bounds(
            startMillis = firstMoment.toInstant().toEpochMilli(),
            endMillis = now.toEpochMilli(),
            localDate = firstMoment.toLocalDate().toString(),
        )
    }

    /** How far before [Bounds.startMillis] the platform is queried, for a span crossing midnight. */
    const val LOOKBACK_MILLIS: Long = 6L * 60 * 60 * 1000

    /**
     * Foreground millis per package, counting only the part of each span inside [bounds].
     *
     * A session that began before the window is credited from the window's start, and
     * one still running at [bounds.endMillis] is credited up to `now` rather than
     * dropped. A pause with no resume in front of it is ignored: the span began at a
     * time this window cannot see, and guessing it would be inventing the number the
     * portal shows a parent.
     */
    fun foregroundMillis(
        events: List<Event>,
        bounds: Bounds,
    ): Map<String, Long> {
        val openSince = HashMap<String, Long>()
        val totals = HashMap<String, Long>()

        fun close(
            packageName: String,
            atMillis: Long,
        ) {
            val started = openSince.remove(packageName) ?: return
            val from = maxOf(started, bounds.startMillis)
            val to = minOf(atMillis, bounds.endMillis)
            if (to > from) totals.merge(packageName, to - from, Long::plus)
        }

        events.sortedBy { it.atMillis }.forEach { event ->
            val at = event.atMillis.coerceIn(bounds.startMillis, bounds.endMillis)
            when (event.kind) {
                // A second resume without a pause in between is the same app already
                // in front (a second activity opening); keeping the earlier start is
                // what stops it being counted twice.
                Kind.RESUMED -> openSince.putIfAbsent(event.packageName, at)
                Kind.PAUSED -> close(event.packageName, at)
            }
        }
        openSince.keys.toList().forEach { packageName -> close(packageName, bounds.endMillis) }

        return totals
    }
}
