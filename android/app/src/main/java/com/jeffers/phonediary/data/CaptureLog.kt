package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * One line of the phone's own receipt: what kind of thing was recorded, when, and for
 * which app — never the content.
 *
 * The README promises that the child can see what is recorded. Until this existed the
 * promise lived only in the parent's portal, which is the one place a child cannot look.
 *
 * Content is excluded on purpose. A second copy of every notification's text and every
 * captured screen would double the places that material lives, on the very device the
 * child hands to a friend — and the diary already holds it. A receipt that says
 * "notification · Messages · 19:42" answers "what do you know about me?" without becoming
 * a second, unmanaged copy of the answer.
 */
@Serializable
data class CaptureRecord(
    /** Epoch millis, wall clock, for display only. */
    val at: Long,
    /** The event type as recorded, e.g. NOTIFICATION_POSTED. */
    val type: String,
    /** A package name or a plain description; never captured content. */
    val label: String,
)

class CaptureLog(
    private val file: File,
) {
    private val serializer = ListSerializer(CaptureRecord.serializer())

    fun record(
        type: String,
        label: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val result =
            runCatching {
                AtomicFileStore.withLock(file) {
                    // The list arrives newest first, so the new record was appended to the
                    // *end* of it and the old loop's `removeAt(0)` threw away the newest
                    // entry instead of the oldest. Sorting oldest-first and slicing the
                    // tail keeps the most recent receipts, which is what the cap is for.
                    // The sort is stable and the new record is appended last, so a
                    // same-millisecond tie still keeps the record being written.
                    val fresh = CaptureRecord(now, type, label.take(80))
                    val kept =
                        (allLocked().filter { now - it.at <= MAX_AGE_MILLIS } + fresh)
                            .sortedBy { it.at }
                            .takeLast(MAX_ENTRIES)
                    val encoded = Json.encodeToString(serializer, kept)
                    AtomicFileStore.writeTextLocked(file, encoded)
                    kept.size
                }
            }
        result
            .onSuccess { Log.i("PD_RECEIPT", "recorded $type ($it kept)") }
            .onFailure { Log.w("PD_RECEIPT", "could not write receipt: ${it.message}", it) }
    }

    /** Newest first, which is the order the list is read in. */
    fun all(): List<CaptureRecord> =
        runCatching {
            AtomicFileStore.withLock(file) { allLocked() }
        }.getOrElse {
            Log.w("PD_RECEIPT", "could not read receipt: ${it.message}")
            emptyList()
        }

    private fun allLocked(): List<CaptureRecord> {
        val encoded = AtomicFileStore.readTextLocked(file) ?: return emptyList()
        return Json.decodeFromString(serializer, encoded).sortedByDescending { it.at }
    }

    /**
     * Counts for today, by plain-word category, largest first.
     *
     * "Today" is the local day containing [now], not a UTC one. It used to be
     * `now - (now % 86_400_000L)`, which is midnight in UTC: for a child in California
     * that boundary falls at 17:00 the previous afternoon, so a receipt read at 23:57
     * counted only the last seven hours and dropped everything from the morning — a
     * day that silently started in the wrong place on the one screen a child reads to
     * check what her family knows. `atStartOfDay(zone)` rather than a fixed offset also
     * survives the two days a year a zone's midnight is skipped or repeated.
     *
     * @param now epoch millis, defaulting to the phone's clock
     * @param zone the day's zone, injectable so a rollover can be tested without a device
     */
    fun today(
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Map<String, Int> {
        val localDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val startMillis = localDate.atStartOfDay(zone).toInstant().toEpochMilli()
        return all()
            .filter { it.at >= startMillis }
            .groupingBy { word(it.type) }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .associate { it.key to it.value }
    }

    fun clear() {
        runCatching { AtomicFileStore.delete(file) }
    }

    companion object {
        const val MAX_ENTRIES = 300
        const val MAX_AGE_MILLIS = 14L * 24 * 60 * 60 * 1000

        fun forContext(context: Context): CaptureLog = CaptureLog(File(context.noBackupFilesDir, "captures.json"))

        /**
         * The verb for a row in the child's list.
         *
         * "23:57 Browser" is ambiguous — opened, closed, or still open — and the list exists
         * so she can check what her family sees. An empty string means the label already
         * says what happened ("Approximate location", "phone restarts").
         */
        fun verb(type: String): String =
            when (type) {
                "APP_FOREGROUND_STARTED" -> "Opened"
                "APP_FOREGROUND_ENDED" -> "Closed"
                "APP_INSTALLED" -> "Installed"
                "APP_UNINSTALLED" -> "Removed"
                "LIMIT_REACHED" -> "Limit reached in"
                else -> ""
            }

        /** Plain words. A child reading their own receipt should not meet an enum. */
        fun word(type: String): String =
            when (type) {
                "NOTIFICATION_POSTED" -> "notifications"
                "SCREEN_TEXT" -> "screens you had open"
                "APP_FOREGROUND_STARTED", "APP_FOREGROUND_ENDED" -> "apps opened"
                "SCREEN_ON", "SCREEN_OFF", "UNLOCK", "LOCK" -> "phone screen on and off"
                "LOCATION_SAMPLE" -> "where the phone was"
                "LIMIT_REACHED" -> "times a limit was reached"
                "BOOT" -> "phone restarts"
                "GUARD_REARMED" -> "times the limits were switched back on"
                else -> "other activity"
            }

        /**
         * The singular of a phrase already produced by [word], for a count of one.
         *
         * Dropping a trailing "s" produced "1 apps opened" and "1 times a limit was
         * reached" — both read as a bug to the child reading her own receipt, which is the
         * one audience this list exists for.
         */
        fun phrase(
            plural: String,
            count: Int,
        ): String = if (count == 1) singular[plural] ?: plural else plural

        private val singular =
            mapOf(
                "notifications" to "notification",
                "screens you had open" to "screen you had open",
                "apps opened" to "app opened",
                "phone restarts" to "phone restart",
                "times a limit was reached" to "time a limit was reached",
                "times the limits were switched back on" to "time the limits were switched back on",
                "phone screen on and off" to "phone screen change",
                "where the phone was" to "place the phone was",
            )

        /**
         * The app or place a record is about, from what the event already carries.
         *
         * With a context the app's own name is used ("Messages"), because a receipt that
         * says "com.example.chat" is a receipt written for a developer. The package slug
         * remains the fallback so the function stays pure and testable without Android.
         */
        fun labelFor(
            event: DeviceEvent,
            context: Context? = null,
        ): String {
            val payload = event.payload
            val pkg =
                payload.stringOrNull("package")
                    ?: payload.stringOrNull("package_name")
            if (pkg != null) {
                val name =
                    context?.let { ctx ->
                        runCatching {
                            val info = ctx.packageManager.getApplicationInfo(pkg, 0)
                            ctx.packageManager.getApplicationLabel(info).toString()
                        }.getOrNull()
                    }
                return name?.takeIf { it.isNotBlank() } ?: pkg.substringAfterLast('.')
            }
            return when (event.eventType) {
                "LOCATION_SAMPLE" -> "Approximate location"
                "LIMIT_REACHED" -> "Daily limit reached"
                else -> ""
            }
        }

        private fun kotlinx.serialization.json.JsonObject.stringOrNull(key: String): String? =
            (this[key] as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
    }
}
