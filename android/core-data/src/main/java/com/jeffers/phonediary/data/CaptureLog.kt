package com.jeffers.phonediary.data

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.jeffers.phonediary.db.CaptureDigest
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import com.jeffers.phonediary.db.toRecord
import com.jeffers.phonediary.db.toRow
import kotlinx.serialization.Serializable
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

/**
 * The receipt, stored beside the queue it describes.
 *
 * The retention rules are the same ones the JSON list had — 14 days and 300 entries, newest
 * kept — but they are `DELETE` statements in the same transaction as the insert now, so a
 * full receipt cannot be read halfway through being trimmed.
 */
class CaptureLog private constructor(
    private val database: PhoneDiaryDatabase?,
    private val appContext: Context?,
) {
    /** Production: the app-wide encrypted store, opened on first use. */
    constructor(context: Context) : this(null, context.applicationContext)

    /** Tests and callers that already hold the store. */
    constructor(database: PhoneDiaryDatabase) : this(database, null)

    fun record(
        type: String,
        label: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val result =
            runCatching {
                val db = requireDatabase()
                db.runInTransaction {
                    val ledger = db.captures()
                    val line = CaptureRecord(now, type, label.take(80)).toRow()
                    ledger.insert(line.copy(digest = CaptureDigest.of(line)))
                    ledger.deleteOlderThan(now - MAX_AGE_MILLIS)
                    ledger.trim(MAX_ENTRIES)
                }
                db.captures().count()
            }
        result
            .onSuccess { Log.i("PD_RECEIPT", "recorded $type ($it kept)") }
            .onFailure { Log.w("PD_RECEIPT", "could not write receipt: ${it.message}", it) }
    }

    /** Newest first, which is the order the list is read in. */
    fun all(): List<CaptureRecord> =
        runCatching {
            requireDatabase().captures().newestFirst().map { it.toRecord() }
        }.getOrElse {
            Log.w("PD_RECEIPT", "could not read receipt: ${it.message}")
            emptyList()
        }

    /**
     * Counts for today, by plain-word category, largest first.
     *
     * "Today" is the local day containing [now], not a UTC one. It used to be
     * `now - (now % 86_400_000L)`, which was midnight in UTC: for a child in California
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
        runCatching { requireDatabase().captures().clear() }
    }

    private fun requireDatabase(): PhoneDiaryDatabase =
        database ?: DiaryDatabase.get(checkNotNull(appContext) { "CaptureLog has neither a store nor a context" })

    companion object {
        const val MAX_ENTRIES = 300
        const val MAX_AGE_MILLIS = 14L * 24 * 60 * 60 * 1000

        fun forContext(context: Context): CaptureLog = CaptureLog(context)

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
        fun word(type: String): String = words[type] ?: "other activity"

        private val words =
            mapOf(
                "NOTIFICATION_POSTED" to "notifications",
                "SCREEN_TEXT" to "screens you had open",
                "APP_FOREGROUND_STARTED" to "apps opened",
                "APP_FOREGROUND_ENDED" to "apps opened",
                "SCREEN_ON" to "phone screen on and off",
                "SCREEN_OFF" to "phone screen on and off",
                "UNLOCK" to "phone screen on and off",
                "LOCK" to "phone screen on and off",
                "LOCATION_SAMPLE" to "where the phone was",
                "LIMIT_REACHED" to "times a limit was reached",
                "BOOT" to "phone restarts",
                "GUARD_REARMED" to "times the limits were switched back on",
                "ADMIN_ACTIVATED" to "asking before the app is removed",
                "ADMIN_DEACTIVATE_REQUESTED" to "times someone asked to remove the app",
                "ADMIN_DEACTIVATED" to "times the app was allowed to be removed",
                "NEW_APP_QUARANTINED" to "new apps waiting for a parent",
                "NEW_APP_APPROVED" to "new apps a parent approved",
                "NEW_APP_QUARANTINE_FAILED" to "new apps the phone could not hold",
                "OVERRIDE_ALLOWED" to "apps allowed for a while",
                "POLICY_DRIFT_HEALED" to "times the phone put its own settings back",
                "POLICY_DRIFT_HEAL_FAILED" to "times the phone could not put its settings back",
                "LOST_MODE_ENGAGED" to "times this phone was marked lost",
                "LOST_MODE_CLEARED" to "times this phone stopped being marked lost",
                "CAMERA_BEDTIME_OFF" to "bedtimes the camera was off",
                "CAMERA_BEDTIME_ON" to "mornings the camera came back",
                "POLICY_AUTO_ROLLBACK" to "automatic policy recoveries",
                "POLICY_CHANGED" to "collection rules changed",
                "POLICY_COSIGN_REJECTED" to "policies refused for missing parent approval",
                "QUEUE_OVERFLOW" to "times the diary was too full to keep everything",
                "QUEUE_QUARANTINED" to "entries the server would not take, kept on this phone",
            )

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
                // A count of one must not read "1 times someone asked to remove the app".
                "times someone asked to remove the app" to "time someone asked to remove the app",
                "times the app was allowed to be removed" to "time the app was allowed to be removed",
                "new apps waiting for a parent" to "new app waiting for a parent",
                "new apps a parent approved" to "new app a parent approved",
                "new apps the phone could not hold" to "new app the phone could not hold",
                "apps allowed for a while" to "app allowed for a while",
                "times the phone put its own settings back" to "time the phone put its own settings back",
                "times the phone could not put its settings back" to "time the phone could not put its settings back",
                "times this phone was marked lost" to "time this phone was marked lost",
                "times this phone stopped being marked lost" to "time this phone stopped being marked lost",
                // These two are counted once a night, so the plural is the normal shape.
                "bedtimes the camera was off" to "bedtime the camera was off",
                "mornings the camera came back" to "morning the camera came back",
                "collection rules changed" to "collection rule changed",
                "entries the server would not take, kept on this phone" to
                    "entry the server would not take, kept on this phone",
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
                            val info =
                                ctx.packageManager.getApplicationInfo(
                                    pkg,
                                    PackageManager.ApplicationInfoFlags.of(0),
                                )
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
