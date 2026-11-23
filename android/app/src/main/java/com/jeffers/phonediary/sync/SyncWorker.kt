package com.jeffers.phonediary.sync

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.apps.AppInventory
import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.data.CommandApplier
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Heartbeat
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyApplier
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.SyncAction
import com.jeffers.phonediary.data.SyncEnvelope
import com.jeffers.phonediary.data.SyncProblem
import com.jeffers.phonediary.data.UsageCollector
import com.jeffers.phonediary.data.syncAction
import com.jeffers.phonediary.device.DeviceInfo
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.location.LocationCollector
import com.jeffers.phonediary.notifications.ConsentStore
import com.jeffers.phonediary.notifications.EventStore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.TimeUnit

/** How long an unchanged app list may go unreported before it is sent again. */
private const val INVENTORY_REFRESH_MS = 24L * 60 * 60 * 1000

/**
 * The sync cycle: collect, upload, record what happened.
 *
 * It does nothing at all when the device is not enrolled, which is what makes
 * it safe to schedule unconditionally at first launch. A failed upload is
 * classified by [syncAction] rather than retried blindly — retrying a stale
 * revision or a consumed token forever would drain the battery for no reason.
 */

class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = performSync(applicationContext)

    companion object {
        const val UNIQUE_PERIODIC = "pd_sync_periodic"
        const val UNIQUE_NOW = "pd_sync_now"

        /**
         * Runs a sync inline, on whatever thread the caller supplies.
         *
         * WorkManager is the right scheduler on a phone, but it is a request, not a
         * promise: on some images the job is scheduled and never dispatched — the
         * diary then looks healthy in the app while the portal shows nothing for a
         * day. A foreground trigger makes "sync now" mean now.
         */
        suspend fun runNow(context: Context): Result =
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                performSync(context)
            }

        /** Records the outcome for the UI; the setter stays private to this object. */
        internal fun recordResult(outcome: String) {
            lastResult = outcome
        }

        /** Last outcome, for the UI and for on-device debugging. */
        @Volatile
        var lastResult: String? = null
            private set
    }
}

object SyncScheduler {
    /** WorkManager's floor for periodic work. */
    private val constraints =
        Constraints
            .Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

    /**
     * The interval is the policy's, floored at 15 minutes because that is the
     * shortest period WorkManager will run at all. Asking for less would not
     * schedule more often; it would silently be rounded, which is worse than a
     * documented floor.
     */
    fun ensurePeriodic(context: Context) {
        val minutes =
            com.jeffers.phonediary.data
                .PolicyStore(context)
                .capture()
                .syncMinutes
        val request =
            PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            SyncWorker.UNIQUE_PERIODIC,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    /** Runs once soon, for the case where the parent is watching the portal. */
    fun syncNow(context: Context) {
        val request =
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            SyncWorker.UNIQUE_NOW,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(SyncWorker.UNIQUE_PERIODIC)
        WorkManager.getInstance(context).cancelUniqueWork(SyncWorker.UNIQUE_NOW)
    }
}

// Long by construction: one pass over collect → policy → limits → upload, with an
// early return per refusal. Extracting steps is tracked in docs/12 §23.11; doing it
// here would change when each side effect happens, which the device tests assert.
@Suppress("LongMethod", "CyclomaticComplexMethod", "TooGenericExceptionCaught")
internal suspend fun performSync(context: android.content.Context): androidx.work.ListenableWorker.Result {
    // Named so the body below is unchanged: it was written against the worker's
    // applicationContext, and this is that value under a different caller.
    val applicationContext = context
    val store = DeviceStore(applicationContext)
    val enrollment =
        store.load() ?: return androidx.work.ListenableWorker.Result
            .success() // not paired: nothing to send

    val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
    api.restoreSession(enrollment.toSession())
    api.persistSessionTo(store)

    // What this phone can actually read, every cycle: permissions change without
    // the app being opened, and a parent staring at a silent location card needs the
    // phone to say "I am not allowed" rather than nothing at all.
    com.jeffers.phonediary.device.CapabilityReporter
        .report(api, applicationContext)

    // The app list changes rarely; upload it only when it has, so a
    // 15-minute cycle does not resend 200 rows every time.
    runCatching {
        val apps = AppInventory.collect(applicationContext)
        val fingerprint = AppInventory.fingerprint(apps)
        // Silent by design until now: a device whose package visibility returned
        // nothing simply never called the RPC, and the parent's app list stayed
        // empty with no error anywhere. One line per sync answers "did it collect,
        // did it send, and if not why" without a debug build.
        android.util.Log.i("PD_INVENTORY", "collected ${apps.size} apps (fingerprint ${fingerprint.take(8)})")
        val prefs = applicationContext.getSharedPreferences("inventory", 0)
        // Two reasons to send, not one. The fingerprint catches "the apps changed".
        // A daily refresh catches "the server no longer has what we sent" — after a
        // database reset the phone's prefs still say "sent", so the parent's app list
        // stayed empty forever and a limit could not be written against anything.
        val lastSent = prefs.getLong("sent_at", 0L)
        val stale = System.currentTimeMillis() - lastSent > INVENTORY_REFRESH_MS
        if (apps.isNotEmpty() && (prefs.getString("fingerprint", null) != fingerprint || stale)) {
            val reported =
                api.rpc(
                    "rpc_report_apps_v1",
                    buildJsonObject {
                        put(
                            "p_apps",
                            kotlinx.serialization.json.JsonArray(
                                apps.map { app ->
                                    buildJsonObject {
                                        put("package", app.packageName)
                                        put("label", app.label)
                                        put("version_name", app.versionName)
                                        put("is_system", app.isSystem)
                                    }
                                },
                            ),
                        )
                    },
                )
            if ("installed" in reported) {
                prefs
                    .edit()
                    .putString("fingerprint", fingerprint)
                    .putLong("sent_at", System.currentTimeMillis())
                    .apply()
                android.util.Log.i(
                    "PD_INVENTORY",
                    "reported ${reported["installed"]} installed, ${reported["removed"]} removed",
                )
            } else {
                android.util.Log.w("PD_INVENTORY", "report returned no counts: $reported")
            }
        } else {
            android.util.Log.i(
                "PD_INVENTORY",
                "skipped: unchanged=${prefs.getString("fingerprint", null) == fingerprint}, stale=$stale",
            )
        }
    }.onFailure { android.util.Log.w("PD_INVENTORY", "inventory failed: ${it.message}", it) }

    // The child's own view of what is blocked and how long things are kept is
    // the same policy the parent set, fetched by the device itself.
    runCatching {
        val capture = api.rpc("rpc_my_capture_policy_v1", buildJsonObject {})
        val blocked =
            capture["blocked"]
                ?.let { element ->
                    kotlinx.serialization.json
                        .JsonArray(
                            (element as? kotlinx.serialization.json.JsonArray).orEmpty(),
                        ).mapNotNull { it.jsonPrimitive.contentOrNull }
                }.orEmpty()
        val days = capture["retention_days"]?.jsonPrimitive?.contentOrNull ?: "7"

        applicationContext
            .getSharedPreferences("capture", 0)
            .edit()
            .putString("blocked", blocked.joinToString(","))
            .putInt("retention_days", days.toIntOrNull() ?: 7)
            .apply()
    }

    // What this phone is, refreshed each cycle: a model string that goes
    // stale after an OS update is worse than no model string.
    runCatching {
        val info = DeviceInfo.collect(applicationContext)
        api.rpc(
            "rpc_update_device_info_v1",
            buildJsonObject {
                put("p_info", buildJsonObject { info.forEach { (k, v) -> put(k, v) } })
            },
        )
    }

    val collector = UsageCollector(applicationContext)
    val usage = collector.todayBuckets()

    // Anything the notification listener recorded since the last cycle.
    val events = EventStore(applicationContext)
    val pendingEvents = events.peek().toMutableList()

    // One position sample per cycle, and only when the policy requires it.
    // A sample rather than a track: enough to answer "did they get there",
    // without building a movement history nobody asked for.
    val policyStore = PolicyStore(applicationContext)
    val required = policyStore.requiredCategories()
    if ("location" in required || "location_precise" in required) {
        val capture = policyStore.capture()
        val precise =
            "location_precise" in required &&
                ConsentStore(applicationContext).locationPreciseEnabled()

        // The interval is the policy's, not the sync cadence: a parent who wants
        // a fix every five minutes should not have to quintuple every other
        // upload to get it. Checked against wall clock rather than the cycle
        // count, so a sync that runs early does not take an extra sample.
        val samplePrefs = applicationContext.getSharedPreferences("location", 0)
        val lastSampleAt = samplePrefs.getLong("last_sample_ms", 0L)
        val nowMillis = System.currentTimeMillis()
        val due = LocationCollector.isDue(lastSampleAt, nowMillis, capture.locationSeconds)

        if (!due) {
            Log.i(
                "PD_LOCATION",
                "not due: ${(nowMillis - lastSampleAt) / 1000}s of ${capture.locationSeconds}s",
            )
        }

        val sample =
            if (due) {
                LocationCollector(applicationContext).currentSample(precise, capture.locationProviders)
            } else {
                null
            }

        if (sample != null) {
            samplePrefs.edit().putLong("last_sample_ms", nowMillis).apply()
            pendingEvents.add(
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = "LOCATION_SAMPLE",
                    // The fix's own instant, not the upload's. A position replayed
                    // from hours ago must land in the hour it belongs to.
                    observedAt =
                        LocationCollector.observedAtIso(
                            sample.fixTimeMillis,
                            System.currentTimeMillis(),
                        ),
                    source = "location_manager",
                    consentCategory = if (precise) "location_precise" else "location",
                    payload = LocationCollector.payloadOf(sample),
                ),
            )
        }
    }

    val envelope =
        SyncEnvelope(
            cycleId = UUID.randomUUID().toString(),
            // Events (foreground transitions, screen on/off) arrive with the
            // notification/accessibility collectors; usage is what exists now.
            events = pendingEvents,
            usage = usage,
            heartbeat =
                Heartbeat(
                    appVersion = BuildConfig.VERSION_NAME,
                    osVersion = android.os.Build.VERSION.RELEASE,
                ),
        )

    return try {
        val result = api.sync(envelope)
        // 0 means the server has no policy for this device yet; it is not an error,
        // it is the state a newly paired phone is in until the parent saves settings.
        val policyRevision =
            result["policy"]
                ?.jsonObject
                ?.get("revision")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toIntOrNull() ?: 0
        store.markSynced(System.currentTimeMillis(), policyRevision)

        // Only drop what the server actually accepted. A failed upload
        // keeps the queue, so a network blip cannot lose the diary.
        val accepted =
            result["events"]
                ?.jsonObject
                ?.get("accepted")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toIntOrNull() ?: 0
        if (pendingEvents.isNotEmpty()) {
            android.util.Log.i("PD_SYNC", "accepted $accepted of ${pendingEvents.size} events")
        }
        if (pendingEvents.isNotEmpty() && accepted == pendingEvents.size) {
            events.removeFirst(accepted)
        }

        // Verification happens on the device, after the upload: the policy
        // is only trusted once its signature checks out against the pinned
        // key, and the verdict is acknowledged either way.
        val policyOutcome =
            runCatching { PolicyApplier.apply(api, PolicyStore(applicationContext)) }
                .getOrDefault(null)

        // Commands are collected after the policy so a grant issued in the
        // same cycle is stored before the guard next consults it.
        var commandOutcome =
            runCatching {
                CommandApplier.apply(
                    api,
                    BonusStore(applicationContext),
                    PauseStore(applicationContext),
                    applicationContext,
                )
            }.getOrDefault(null)

        // A policy_refresh means "send it now": fetch again rather than
        // waiting for the next fifteen-minute window.
        if (commandOutcome is CommandApplier.Outcome.Applied && commandOutcome.refreshPolicy) {
            val refreshed =
                runCatching { PolicyApplier.apply(api, PolicyStore(applicationContext)) }
                    .getOrDefault(null)
            SyncWorker.recordResult("policy_refresh -> $refreshed")
        }

        SyncWorker.recordResult("$result policy=$policyOutcome commands=$commandOutcome")
        androidx.work.ListenableWorker.Result
            .success()
    } catch (e: ApiException) {
        val action = e.error.syncAction()
        SyncWorker.recordResult("${e.error}: ${e.message}")
        when (action) {
            SyncAction.RETRY_LATER ->
                androidx.work.ListenableWorker.Result
                    .retry()
            // Re-authentication needs the UI; a worker cannot prompt.
            SyncAction.RE_AUTHENTICATE -> {
                DeviceStore(applicationContext).markSyncProblem(SyncProblem.REAUTH_REQUIRED)
                androidx.work.ListenableWorker.Result
                    .failure()
            }
            // 403/404 is the server saying it does not know this device. Dropping it
            // as "success" left the phone repeating "This phone is set up" forever
            // while nothing was recorded, so the refusal has to be remembered.
            SyncAction.SURFACE_TO_USER -> {
                DeviceStore(applicationContext).markSyncProblem(SyncProblem.DEVICE_UNKNOWN)
                androidx.work.ListenableWorker.Result
                    .success()
            }
            SyncAction.DROP_AND_REPORT ->
                androidx.work.ListenableWorker.Result
                    .success()
            SyncAction.RETRY_NOW ->
                androidx.work.ListenableWorker.Result
                    .retry()
        }
    } catch (e: Exception) {
        SyncWorker.recordResult("unexpected: ${e.message}")
        // A silent retry is indistinguishable from a healthy phone: the queue stays
        // full, nothing is uploaded, and the only symptom is a diary with gaps. Log
        // the reason so "it stopped working" has an answer.
        android.util.Log.w("PD_SYNC", "sync failed: ${e.message}", e)
        androidx.work.ListenableWorker.Result
            .retry()
    }
}
