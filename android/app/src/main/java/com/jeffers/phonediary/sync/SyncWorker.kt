package com.jeffers.phonediary.sync

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.apps.AppInventory
import com.jeffers.phonediary.apps.AppLabelCache
import com.jeffers.phonediary.apps.QuarantineController
import com.jeffers.phonediary.comms.CallLogCollector
import com.jeffers.phonediary.comms.MmsLogCollector
import com.jeffers.phonediary.comms.SmsLogCollector
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.ContextSnapshotCollector
import com.jeffers.phonediary.data.ContextSnapshotDecision
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.Heartbeat
import com.jeffers.phonediary.data.MonotonicStamp
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.SyncAction
import com.jeffers.phonediary.data.SyncEnvelope
import com.jeffers.phonediary.data.SyncProblem
import com.jeffers.phonediary.data.UsageCollector
import com.jeffers.phonediary.data.ensureBreakGlassSeed
import com.jeffers.phonediary.data.hasDeviceSigningKey
import com.jeffers.phonediary.data.pruneUploadedScreenshots
import com.jeffers.phonediary.data.syncAction
import com.jeffers.phonediary.data.syncProblem
import com.jeffers.phonediary.data.takeWithinByteBudget
import com.jeffers.phonediary.data.uploadPendingScreenshots
import com.jeffers.phonediary.device.DeviceInfo
import com.jeffers.phonediary.files.FileInventoryCollector
import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.location.LocationCollector
import com.jeffers.phonediary.notifications.ConsentStore
import com.jeffers.phonediary.security.TrustedClockStore
import com.jeffers.phonediary.sync.CommandApplier
import com.jeffers.phonediary.sync.PolicyApplier
import com.jeffers.phonediary.update.InstalledBinaryReport
import com.jeffers.phonediary.update.UpdateClockAnchor
import com.jeffers.phonediary.update.UpdateClockAnchorStore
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
    override suspend fun doWork(): Result =
        performSync(applicationContext).also {
            // After every background sync, so the notice appears on a phone whose app is not
            // being opened — which is precisely the case where nobody would otherwise notice.
            com.jeffers.phonediary.limits.LimitsWatchdog
                .refresh(applicationContext)
        }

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

/** Refresh window used by the periodic session timer. */
internal const val SESSION_REFRESH_LEAD_SECONDS = 20 * 60L

/**
 * Lightweight timer-backed auth maintenance. It refreshes only when the access token is
 * within the lead window; diary collection remains in [SyncWorker].
 */
class SessionRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val store = DeviceStore(applicationContext)
            val enrollment = store.load() ?: return@withContext Result.success()
            // A session with no refresh token can still be recovered when the device holds
            // its enrolled signing key; only bail out immediately when neither is available.
            val missingToken = enrollment.toSession().missingToken()
            if (missingToken != null && !enrollment.hasDeviceSigningKey()) {
                Log.e("PD_SYNC", "the stored session cannot be renewed; not refreshing")
                store.markSyncProblem(SyncProblem.SESSION_UNUSABLE)
                return@withContext Result.success()
            }
            val now = System.currentTimeMillis() / 1_000L
            if (missingToken == null && enrollment.expiresAtEpochSeconds > now + SESSION_REFRESH_LEAD_SECONDS) {
                return@withContext Result.success()
            }
            val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
            api.restoreSession(enrollment.toSession())
            api.persistSessionTo(store)
            val outcome = runCatching { api.refreshSession() }
            val error = outcome.exceptionOrNull()
            if (error != null) {
                Log.e("PD_SYNC", "the session refresh failed: ${error.message}")
                val refusal = (error as? ApiException)?.error
                if (refusal == null || refusal.syncAction() == SyncAction.RETRY_LATER) {
                    return@withContext Result.retry()
                }
                store.markSyncProblem(refusal.syncProblem() ?: SyncProblem.REAUTH_REQUIRED)
                return@withContext Result.success()
            }
            when {
                outcome.getOrNull() != null -> Result.success()
                missingToken != null -> {
                    store.markSyncProblem(SyncProblem.SESSION_UNUSABLE)
                    Result.success()
                }
                else -> Result.retry()
            }
        }

    companion object {
        internal fun recoverMissingSessionOrStop(
            store: DeviceStore,
            api: PhoneDiaryApi,
        ): ListenableWorker.Result? {
            val outcome = runCatching { api.refreshSession() }
            val error = outcome.exceptionOrNull()
            if (error != null) {
                Log.e("PD_SYNC", "device-key session recovery failed: ${error.message}")
                val refusal = (error as? ApiException)?.error
                if (refusal == null || refusal.syncAction() == SyncAction.RETRY_LATER) {
                    return ListenableWorker.Result.retry()
                }
                store.markSyncProblem(refusal.syncProblem() ?: SyncProblem.REAUTH_REQUIRED)
                return ListenableWorker.Result.success()
            }
            if (outcome.getOrNull() == null) {
                Log.e("PD_SYNC", "the stored session is unusable and could not be recovered")
                store.markSyncProblem(SyncProblem.SESSION_UNUSABLE)
                return ListenableWorker.Result.success()
            }
            return null
        }
    }
}

object SyncScheduler {
    /** WorkManager's floor for periodic work. */
    private val constraints =
        Constraints
            .Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

    /** The interval is the policy's, floored at WorkManager's 15-minute minimum. */
    fun ensurePeriodic(context: Context) {
        val minutes = PolicyStore(context).capture().syncMinutes
        val request =
            PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            SyncWorker.UNIQUE_PERIODIC,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
        val sessionRefresh =
            PeriodicWorkRequestBuilder<SessionRefreshWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "pd_session_refresh",
            ExistingPeriodicWorkPolicy.UPDATE,
            sessionRefresh,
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
        WorkManager.getInstance(context).cancelUniqueWork("pd_session_refresh")
    }
}

/**
 * One sync pass, in named steps.
 *
 * The split is not cosmetic: every boundary is a point where the phone learns something,
 * and the order is asserted by the device tests —
 * capabilities before inventory (a first look must know what the phone can read),
 * inventory before policy (a limit can only name an app the server has heard of),
 * policy before collection (this pass reads the policy it just stored),
 * upload before applying the policy that comes back (the verdict is acknowledged
 * against it). Extracting the steps blind would reorder those side effects silently,
 * which is why the order is written down here as well as enforced there.
 *
 * The gate is the other half of that promise: the steps only hold their order if no second
 * pass is interleaved with them.
 */
internal suspend fun performSync(context: Context): ListenableWorker.Result = SyncGate.run { performSyncOnce(context) }

/**
 * @param isolated true on the pass that follows a poison-pill isolation, so a second
 *   permanent refusal is reported rather than bisected again and again.
 */
private suspend fun performSyncOnce(
    context: Context,
    isolated: Boolean = false,
): ListenableWorker.Result {
    val store = DeviceStore(context)
    // Not paired: nothing to send. The screens read this same store, so this is a
    // correct silence rather than a swallowed error.
    val enrollment = store.load() ?: return ListenableWorker.Result.success()
    val missingToken = enrollment.toSession().missingToken()
    if (missingToken != null && !enrollment.hasDeviceSigningKey()) {
        Log.e("PD_SYNC", "the stored session is unusable; not syncing")
        store.markSyncProblem(SyncProblem.SESSION_UNUSABLE)
        return ListenableWorker.Result.success()
    }

    val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
    api.restoreSession(enrollment.toSession())
    api.persistSessionTo(store)
    if (missingToken != null) {
        SessionRefreshWorker.recoverMissingSessionOrStop(store, api)?.let { return it }
    }

    // Push is an accelerator and must never fail a sync, so this is best-effort:
    // it re-asserts the saved registration on the sync cadence, which is what
    // notices a distributor that dropped the registration without telling us.
    com.jeffers.phonediary.push.PushRegistrationReconciler
        .reconcileIfDue(context)

    // A sync is also the phone's heartbeat: ask whether the binary that is running is the one
    // a parent pinned, so a swap made outside the updater is reported here as well as on
    // MY_PACKAGE_REPLACED (KB-W12-02D, RG-14). Best-effort; a sync must not fail for it.
    runCatching { InstalledBinaryReport.check(context) }

    reportCapabilities(api, context)
    uploadInventory(api, context)
    rememberCapturePolicy(api, context)
    // Communication collectors run after rememberCapturePolicy so newly enabled SMS, MMS,
    // or call-log categories collect on the very same sync cycle.
    runCatching { SmsLogCollector.collect(context, emergencyStopActive = !CollectionGateStore.isOpen(context)) }
    runCatching { MmsLogCollector.collect(context, emergencyStopActive = !CollectionGateStore.isOpen(context)) }
    runCatching { CallLogCollector.collect(context, emergencyStopActive = !CollectionGateStore.isOpen(context)) }
    reportContextSnapshot(api, context)
    // Once per phone: hand the server a sealed copy of the break-glass seed so a parent can
    // be given an offline code. Best-effort and throttled — a sync must not fail because a
    // deployment has no BREAKGLASS_KEK configured.
    ensureBreakGlassSeed(context, api)
    uploadDeviceInfo(api, context, enrollment.deviceId)

    val usageToday = UsageCollector(context).collectToday()
    val usage = usageToday.buckets
    val usageTruncated = usageToday.truncatedPackageCount
    val events = EventStore(context)
    // The file inventory, once a day and only behind the file_system consent, its policy
    // requirement and the all-files grant. It queues FILE_INVENTORY rows, so it runs before
    // the queue is read: a scan that landed after `peek()` would wait for the next sync.
    runCatching { FileInventoryCollector.sync(context, events) }
    // Only what came out of the store can be removed from it: the location sample below is
    // held in memory for this envelope, and counting it as queued would drop a stored event
    // on the strength of an event the store never had.
    val queued = events.peek().takeWithinByteBudget()
    val pending = queued.toMutableList()
    appendLocationSample(context, pending, events)
    appendCellularUsage(context, pending)

    val timezone = java.util.TimeZone.getDefault()
    val envelope =
        attachDeviceProof(
            SyncEnvelope(
                cycleId = UUID.randomUUID().toString(),
                // Events (foreground transitions, screen on/off) arrive with the
                // notification/accessibility collectors; usage is what exists now.
                events = pending,
                usage = usage,
                usageTruncatedPackageCount = usageTruncated,
                heartbeat =
                    Heartbeat(
                        appVersion = BuildConfig.VERSION_NAME,
                        osVersion = android.os.Build.VERSION.RELEASE,
                        timezone = timezone.id,
                    ),
            ),
            store,
        )

    return uploadAndApply(context, api, store, events, queued.size, pending, envelope, isolated)
}

/** The app list — only when it changed, or when a day has passed since it was sent. */
private suspend fun uploadInventory(
    api: PhoneDiaryApi,
    context: Context,
) {
    runCatching {
        // The waiting set is this phone's own state, so it is joined here rather than inside
        // the collector: an app that arrives in quarantine changes the inventory the parent
        // sees, and that change has to move the fingerprint or the portal would go on
        // showing the previous answer until the daily refresh.
        val waiting = QuarantineController.pending(context)
        val collected = AppInventory.collect(context)
        val apps = collected.map { app -> app.copy(quarantined = app.packageName in waiting) }
        val fingerprint = AppInventory.fingerprint(apps)
        // Remembered whether or not this pass uploads. The cache is what makes a later
        // uninstall readable, and that has nothing to do with the fingerprint being
        // unchanged — the removal may happen on a day the inventory was never re-sent.
        val remembered = AppLabelCache(context).remember(apps)
        // Silent by design until now: a device whose package visibility returned
        // nothing simply never called the RPC, and the parent's app list stayed
        // empty with no error anywhere. One line per sync answers "did it collect,
        // did it send, and if not why" without a debug build.
        Log.i(
            "PD_INVENTORY",
            "collected ${apps.size} apps, remembered $remembered labels (fingerprint ${fingerprint.take(8)})",
        )
        val prefs = context.getSharedPreferences(AppLabelCache.PREFS, 0)
        // Two reasons to send, not one. The fingerprint catches "the apps changed".
        // A daily refresh catches "the server no longer has what we sent" — after a
        // database reset the phone's prefs still say "sent", so the parent's app list
        // stayed empty forever and a limit could not be written against anything.
        val lastSent = prefs.getLong("sent_at", 0L)
        val stale = System.currentTimeMillis() - lastSent > INVENTORY_REFRESH_MS
        if (apps.isNotEmpty() && (prefs.getString("fingerprint", null) != fingerprint || stale)) {
            val enrollment = DeviceStore(context).load()
            val proof = enrollment?.let { inventoryProof(it, apps) }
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
                                        put("quarantined", app.quarantined)
                                    }
                                },
                            ),
                        )
                        if (proof != null) put("p_proof", proof)
                    },
                )
            if ("installed" in reported) {
                prefs
                    .edit()
                    .putString("fingerprint", fingerprint)
                    .putLong("sent_at", System.currentTimeMillis())
                    .apply()
                Log.i(
                    "PD_INVENTORY",
                    "reported ${reported["installed"]} installed, ${reported["removed"]} removed",
                )
            } else {
                Log.w("PD_INVENTORY", "report returned no counts: $reported")
            }
        } else {
            Log.i(
                "PD_INVENTORY",
                "skipped: unchanged=${prefs.getString("fingerprint", null) == fingerprint}, stale=$stale",
            )
        }
    }.onFailure { Log.w("PD_INVENTORY", "inventory failed: ${it.message}", it) }
}

/** Reports each closed-vocabulary context field at most once per local floor. */
private fun reportContextSnapshot(
    api: PhoneDiaryApi,
    context: Context,
) {
    val prefs = context.getSharedPreferences("context_snapshot", 0)
    val now = System.currentTimeMillis()
    val last = prefs.getLong("last_attempt_ms", 0L)
    if (!ContextSnapshotDecision.isDue(last, now)) return

    // Mark before the request: throttled/shed are final server verdicts and must not be
    // retried or queued. A network failure is handled by the normal sync cadence.
    prefs.edit().putLong("last_attempt_ms", now).apply()
    runCatching {
        val response =
            api.rpc(
                "rpc_report_context_snapshot_v1",
                buildJsonObject { put("p_fields", ContextSnapshotCollector(context).collect()) },
            )
        val status =
            when {
                response["shed"]?.jsonPrimitive?.contentOrNull == "true" ->
                    com.jeffers.phonediary.data.SnapshotReportStatus.SHED
                response["throttled"]?.jsonPrimitive?.contentOrNull == "true" ->
                    com.jeffers.phonediary.data.SnapshotReportStatus.THROTTLED
                response["stored"]?.jsonPrimitive?.contentOrNull == "true" ->
                    com.jeffers.phonediary.data.SnapshotReportStatus.STORED
                else -> "unknown"
            }
        Log.i("PD_CONTEXT", "context snapshot result=$status")
    }.onFailure { error -> Log.w("PD_CONTEXT", "context snapshot unavailable: ${error.message}") }
}

/** The child's own view of what is blocked and how long things are kept. */
private suspend fun rememberCapturePolicy(
    api: PhoneDiaryApi,
    context: Context,
) {
    // The same policy the parent set, fetched by the device itself, so the phone can
    // tell the child what is happening to them without asking the parent's portal.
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

        context
            .getSharedPreferences("capture", 0)
            .edit()
            .putString("blocked", blocked.joinToString(","))
            .putInt("retention_days", days.toIntOrNull() ?: 7)
            .apply()
    }
}

/** What this phone is — uploaded when changed (e.g. OS update) or once per 24 hours. */
private suspend fun uploadDeviceInfo(
    api: PhoneDiaryApi,
    context: Context,
    deviceId: String,
) {
    runCatching {
        val info = DeviceInfo.collect(context)
        val fingerprint = "$deviceId:${DeviceInfoSyncDecision.fingerprint(info)}"
        val prefs = context.getSharedPreferences("device_info_sync", 0)
        val now = System.currentTimeMillis()
        if (!DeviceInfoSyncDecision.shouldUpload(
                previousFingerprint = prefs.getString("fingerprint", null),
                currentFingerprint = fingerprint,
                lastSentAtMs = prefs.getLong("last_sent_ms", 0L),
                nowMs = now,
            )
        ) {
            return
        }
        api.rpc(
            "rpc_update_device_info_v1",
            buildJsonObject {
                put("p_info", buildJsonObject { info.forEach { (k, v) -> put(k, v) } })
            },
        )
        prefs
            .edit()
            .putString("fingerprint", fingerprint)
            .putLong("last_sent_ms", now)
            .apply()
    }
}

/** One position sample, when the policy requires it and the interval has elapsed. */
private fun appendLocationSample(
    context: Context,
    pending: MutableList<DeviceEvent>,
    events: EventStore,
) {
    // A sample rather than a track: enough to answer "did they get there", without
    // building a movement history nobody asked for.
    val policyStore = PolicyStore(context)
    val required = policyStore.requiredCategories()
    if ("location" !in required && "location_coarse" !in required && "location_precise" !in required) return

    val capture = policyStore.capture()
    // Both precision levels are local opt-ins. A policy requirement alone must never cause a
    // coarse fix to be collected when the child has not enabled the matching category.
    val coarseCategory =
        when {
            "location_coarse" in required -> "location_coarse"
            "location" in required -> "location"
            else -> null
        }
    val coarseAllowed =
        coarseCategory != null &&
            CollectionGate.allows("location") &&
            ConsentPreferences(context).categoryOptedIn(coarseCategory)
    val precise =
        "location_precise" in required &&
            CollectionGate.allows("location_precise") &&
            ConsentStore(context).locationPreciseEnabled()
    if (!coarseAllowed && !precise) return

    // The interval is the policy's, not the sync cadence: a parent who wants a fix every
    // five minutes should not have to quintuple every other upload to get it. Checked
    // against wall clock rather than the cycle count, so a sync that runs early does not
    // take an extra sample.
    val samplePrefs = context.getSharedPreferences("location", 0)
    val lastSampleAt = samplePrefs.getLong("last_sample_ms", 0L)
    val nowMillis = System.currentTimeMillis()
    if (!LocationCollector.isDue(lastSampleAt, nowMillis, capture.locationSeconds)) {
        Log.i(
            "PD_LOCATION",
            "not due: ${(nowMillis - lastSampleAt) / 1000}s of ${capture.locationSeconds}s",
        )
        return
    }

    val sample = LocationCollector(context).currentSample(precise, capture.locationProviders) ?: return
    samplePrefs.edit().putLong("last_sample_ms", nowMillis).apply()
    val stampedLocation =
        MonotonicStamp.attach(
            DeviceEvent(
                eventId = UUID.randomUUID().toString(),
                eventType = "LOCATION_SAMPLE",
                // The fix's own instant, not the upload's. A position replayed from hours
                // ago must land in the hour it belongs to.
                observedAt =
                    LocationCollector.observedAtIso(
                        sample.fixTimeMillis,
                        System.currentTimeMillis(),
                    ),
                source = "location_manager",
                consentCategory = if (precise) "location_precise" else "location",
                payload = LocationCollector.payloadOf(sample),
                // This event is sent without being queued, so it takes its number from the same
                // counter the queue does — otherwise the one event a parent is most likely to
                // ask about would be the one with no position in the sequence (R6-01).
                localSeq = events.reserveLocalSeq(),
            ),
            MonotonicStamp.fromContext(context),
        )
    pending.add(stampedLocation)
}

private fun appendCellularUsage(
    context: Context,
    pending: MutableList<DeviceEvent>,
) {
    val store = PolicyStore(context)
    val now = System.currentTimeMillis()
    val reports =
        com.jeffers.phonediary.data.CellularUsageCollector(context).reports(
            store.managedPackages(),
            now - 24L * 60 * 60 * 1000,
            now,
        )
    val reading = MonotonicStamp.fromContext(context)
    reports.forEach { report ->
        pending +=
            MonotonicStamp.attach(
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = "CELLULAR_USAGE",
                    observedAt = report.observedAt,
                    source = "network_stats",
                    payload =
                        buildJsonObject {
                            put("package", report.packageName)
                            put("status", report.status)
                            put("bytes", report.bytes)
                        },
                ),
                reading,
            )
    }
}

/**
 * Uploads the pass, then applies whatever came back.
 *
 * The failures are classified rather than retried blindly: a stale revision or a
 * consumed token retried forever drains the battery for no reason, and a phone the
 * server does not recognise has to be remembered as such instead of reporting success.
 *
 * The broad `catch (Exception)` is the feature here: an unrecognised failure must still
 * be logged and retried, or the diary stops with no evidence at all. Narrowing it to
 * `IOException` would let a decode error kill the worker silently, which is the failure
 * nobody can diagnose from the portal.
 */
@Suppress("TooGenericExceptionCaught") // see the note in the KDoc above
private suspend fun uploadAndApply(
    context: Context,
    api: PhoneDiaryApi,
    store: DeviceStore,
    events: EventStore,
    queued: Int,
    pending: List<DeviceEvent>,
    envelope: SyncEnvelope,
    isolated: Boolean,
): ListenableWorker.Result =
    try {
        val uploadedPendingScreenshots = uploadPendingScreenshots(context, api, pending)
        val result = api.sync(envelope)
        PolicyRollbackCoordinator.recordSuccess(context)
        // The server's own time, remembered against this boot. The release gate's expiry is
        // compared against this rather than the wall clock, because a clock the child can set
        // is not a deadline (KB-W12-02D). Best effort: a phone that cannot record it keeps the
        // previous anchor, and failing to parse simply leaves the gate unanchored.
        runCatching {
            val serverTime = UpdateClockAnchor.epochMillis(result["server_time"]?.jsonPrimitive?.contentOrNull)
            UpdateClockAnchorStore(context).record(serverTime)
            // The same answer anchors the trusted clock the security decisions read: the
            // break-glass lockout, the pause, the graduation date. A phone that has not
            // synced since its last boot has no anchor, and those callers refuse rather
            // than compare a wall clock the child can set.
            TrustedClockStore(context).learn(serverTime)
        }
        // 0 means the server has no policy for this device yet; it is not an error, it
        // is the state a newly paired phone is in until the parent saves settings.
        val policyRevision =
            result["policy"]
                ?.jsonObject
                ?.get("revision")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toIntOrNull() ?: 0
        store.markSynced(System.currentTimeMillis(), policyRevision)

        // The server answers for the whole batch: `accepted` rows it stored, `rejected` rows
        // it will never store (malformed, too old, or a replay it already has), `blocked`
        // rows a parent asked it not to keep. All three are final answers, so all three
        // leave the queue. Waiting for `accepted == sent` was what pinned a phone whose
        // envelope held one blocked or already-stored event: every pass re-sent the same
        // events, the server discarded them again, and the queue never moved.
        val settlement = QueueAdvance.settled(queued, pending.size, result)
        if (settlement.removable > 0) {
            events.removeFirst(settlement.removable)
            pruneUploadedScreenshots(
                context,
                pending.take(settlement.removable).map { it.eventId }.filter { it in uploadedPendingScreenshots },
            )
            // The queue moved, which is the exit from QUEUE_QUARANTINED: the rows that were
            // refused are no longer in front of it. The dead letters themselves stay on the
            // shelf -- recovery ends the state, not the evidence (R12-A1-05).
            events.settled()
        }
        if (pending.isNotEmpty()) {
            Log.i(
                "PD_SYNC",
                "events accepted ${settlement.accepted}, " +
                    "rejected ${settlement.rejected ?: "unreported"}, " +
                    "blocked ${settlement.blocked ?: 0} of ${pending.size}; " +
                    "dropping ${settlement.removable} from the queue",
            )
        }

        // Verification happens on the device, after the upload: the policy is only
        // trusted once its signature checks out against the pinned key, and the verdict
        // is acknowledged either way.
        var policyOutcome = applyPolicy(api, context)

        // Consent is recorded only after the verified policy categories, native capability
        // report, and the child's explicit category opt-in all agree. A backend that has not
        // received the forward migration yet is a pending sync, not a reason to drop events.
        val consentOutcome =
            runCatching {
                com.jeffers.phonediary.consent.ConsentCoordinator
                    .syncRequiredCategories(context, api, PolicyStore(context))
            }.getOrNull()
        if (consentOutcome != null &&
            (consentOutcome.recorded.isNotEmpty() || consentOutcome.pendingPermission.isNotEmpty())
        ) {
            Log.i(
                "PD_CONSENT",
                "recorded=${consentOutcome.recorded} pending=${consentOutcome.pendingPermission}",
            )
        }

        // Commands are collected after the policy so a grant issued in the same cycle is
        // stored before the guard next consults it.
        val commandOutcome =
            runCatching {
                CommandApplier.apply(
                    api,
                    BonusStore(context),
                    PauseStore(context),
                    context,
                )
            }.getOrDefault(null)

        // A policy_refresh means "send it now": fetch again rather than waiting for the
        // next fifteen-minute window.
        if (commandOutcome is CommandApplier.Outcome.Applied && commandOutcome.refreshPolicy) {
            policyOutcome = applyPolicy(api, context)
            SyncWorker.recordResult("policy_refresh -> $policyOutcome")
        }

        // The last verdict is the one that stands: the refresh above can replace an
        // earlier refusal with an acceptance, and the setup screen must not keep
        // claiming the phone refused something it has since applied.
        recordPolicyRefusal(store, policyOutcome)

        SyncWorker.recordResult("$result policy=$policyOutcome commands=$commandOutcome")
        ListenableWorker.Result.success()
    } catch (e: ApiException) {
        // A batch the server refuses for its content is bisected before anything else:
        // retrying it whole is what pinned the queue, and blaming the device is what made
        // the phone claim it had been removed from the family.
        val stored = pending.take(queued.coerceIn(0, pending.size))
        if (!isolated && PoisonPill.isBatchRejection(e.error) && stored.isNotEmpty()) {
            return isolateAndRecover(api, events, stored) { performSyncOnce(context, isolated = true) }
        }
        PolicyRollbackCoordinator.recordFailure(context)
        classifyFailure(store, e)
    } catch (e: Exception) {
        SyncWorker.recordResult("unexpected: ${e.message}")
        // A silent retry is indistinguishable from a healthy phone: the queue stays
        // full, nothing is uploaded, and the only symptom is a diary with gaps. Log the
        // reason so "it stopped working" has an answer.
        Log.w("PD_SYNC", "sync failed: ${e.message}", e)
        PolicyRollbackCoordinator.recordFailure(context)
        ListenableWorker.Result.retry()
    }

/**
 * Turns a refused policy into something the phone's owner can see.
 *
 * PolicyApplier already acknowledges the refusal to the server, so the parent's page can
 * say why. This is the other half: without it the phone's own screen said nothing, and a
 * policy the phone refuses every fifteen minutes looked exactly like a healthy one. The
 * problem is recorded, not thrown — the sync itself completed, the events were accepted,
 * and the rules already stored still apply.
 */
private fun recordPolicyRefusal(
    store: DeviceStore,
    outcome: PolicyApplier.Outcome?,
) {
    if (outcome !is PolicyApplier.Outcome.Rejected) return
    Log.w("PD_SYNC", "policy refused: revision ${outcome.revision} (${outcome.reason})")
    store.markSyncProblem(SyncProblem.rejection(outcome.reason))
}

/** The refusal, turned into the one thing the worker can do about it. */
private fun classifyFailure(
    store: DeviceStore,
    e: ApiException,
): ListenableWorker.Result {
    val action = e.error.syncAction()
    SyncWorker.recordResult("${e.error}: ${e.message}")
    // Every refusal gets a line. This path used to record the reason in the device's own
    // store only, so a phone retrying forever looked identical to a healthy one in
    // logcat — the exact silence the review kept finding.
    Log.w("PD_SYNC", "sync refused: ${e.error} (${e.message}) -> $action")
    return when (action) {
        SyncAction.RETRY_LATER -> ListenableWorker.Result.retry()
        // Re-authentication needs the UI; a worker cannot prompt.
        SyncAction.RE_AUTHENTICATE -> {
            store.markSyncProblem(SyncProblem.REAUTH_REQUIRED)
            ListenableWorker.Result.failure()
        }
        // The device row is gone, or the session cannot be renewed at all. Both need the
        // same human action and read very differently, so the mapping (not this branch)
        // decides which value is stored: SESSION_UNUSABLE for a sign-in that was handed
        // back broken, DEVICE_UNKNOWN for a family that removed the phone.
        SyncAction.SURFACE_TO_USER -> {
            store.markSyncProblem(e.error.syncProblem() ?: SyncProblem.DEVICE_UNKNOWN)
            ListenableWorker.Result.success()
        }
        SyncAction.DROP_AND_REPORT -> ListenableWorker.Result.success()
        SyncAction.RETRY_NOW -> ListenableWorker.Result.retry()
    }
}
