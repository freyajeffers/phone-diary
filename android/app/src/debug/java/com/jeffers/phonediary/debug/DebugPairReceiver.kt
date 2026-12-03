package com.jeffers.phonediary.debug

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.SystemClock
import android.util.Log
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.EnrollmentService
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.location.LocationCollector
import com.jeffers.phonediary.location.LocationPrecision
import com.jeffers.phonediary.notifications.ConsentStore
import com.jeffers.phonediary.notifications.EventStore
import com.jeffers.phonediary.security.DeviceKeyVault
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.PolicyVerifier
import com.jeffers.phonediary.sync.SyncScheduler
import kotlinx.serialization.json.put
import java.io.File

/**
 * Debug-only entry point so device testing can exercise real pairing and sync
 * without driving the UI with `input tap` coordinates.
 *
 * It lives in `src/debug`, so it is not present in a release build at all —
 * this is test scaffolding that cannot ship. It calls the same
 * [EnrollmentService] the onboarding screen uses, so what it proves is what the
 * real path does.
 *
 *   adb shell am broadcast -a com.jeffers.phonediary.DEBUG_PAIR \
 *     --es code ABCD2345 --es nickname "Waydroid test phone"
 *   adb shell am broadcast -a com.jeffers.phonediary.DEBUG_SYNC
 *   adb shell am broadcast -a com.jeffers.phonediary.DEBUG_CONSENT --es category location_precise --ez enabled true
 *   adb shell am broadcast -a com.jeffers.phonediary.DEBUG_LOCATION \
 *     --es lat 39.5296 --es lon -119.8138 --es accuracy 8
 */
class DebugPairReceiver : BroadcastReceiver() {
    // Debug-only receiver: the enforcement harness grants ACCESS_FINE_LOCATION before
    // driving the app, and the mock-location app-op must be granted separately. Lint
    // cannot see either, so the check is documented rather than duplicated here.
    @SuppressLint("MissingPermission")
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val appContext = context.applicationContext
        val pending = goAsync()

        Thread {
            try {
                when (intent.action) {
                    ACTION_PAIR -> {
                        val code = intent.getStringExtra("code")
                        val nickname = intent.getStringExtra("nickname") ?: "Waydroid test phone"
                        if (code.isNullOrBlank()) {
                            Log.w(TAG, "pair: missing code")
                            return@Thread
                        }
                        val result = EnrollmentService.pair(appContext, code, nickname)
                        result.fold(
                            onSuccess = { enrollment ->
                                Log.i(TAG, "pair: ok device=${enrollment.deviceId} family=${enrollment.familyId}")
                                SyncScheduler.ensurePeriodic(appContext)
                                SyncScheduler.syncNow(appContext)
                            },
                            onFailure = { error -> Log.e(TAG, "pair: failed ${error.message}", error) },
                        )
                    }

                    ACTION_SYNC -> {
                        SyncScheduler.syncNow(appContext)
                        Log.i(TAG, "sync: requested")
                    }

                    // Enables consent the way the UI does: locally first, then recorded
                    // on the server. Consent is intentionally not revocable.
                    ACTION_CONSENT -> {
                        val enabled = intent.getBooleanExtra("enabled", true)
                        if (!enabled) {
                            Log.w(TAG, "consent: revocation is not supported")
                            return@Thread
                        }
                        val category = intent.getStringExtra("category") ?: "notification_text"
                        when (category) {
                            "location_precise" -> ConsentStore(appContext).enableLocationPrecise()
                            "notification_text" -> ConsentStore(appContext).enableNotificationText()
                            // Coarse location has no local toggle: it is granted during
                            // onboarding and enforced by the server, so only the record
                            // matters here.
                            "location" -> Unit
                            else -> {
                                Log.w(TAG, "consent: unknown category '$category'")
                                return@Thread
                            }
                        }

                        val store = DeviceStore(appContext)
                        val enrollment = store.load()
                        if (enrollment == null) {
                            Log.w(TAG, "consent: stored locally, but not enrolled so not recorded server-side")
                            return@Thread
                        }

                        val result =
                            runCatching {
                                val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
                                api.restoreSession(enrollment.toSession())
                                api.rpc(
                                    "rpc_record_consent_v1",
                                    kotlinx.serialization.json.buildJsonObject {
                                        put("p_category", category)
                                        put("p_enabled", true)
                                        put("p_disclosure_version", 1)
                                        put("p_source", "settings")
                                    },
                                )
                            }
                        Log.i(TAG, "consent: enabled=true server=${result.getOrNull() ?: result.exceptionOrNull()}")
                    }

                    // Puts a fix where the production collector looks, instead of
                    // building an event by hand: the sample still travels
                    // LocationManager -> LocationCollector -> payload -> sync, so what
                    // this proves is the real path, not a shortcut around it. The phone
                    // reports is_mocked=true, which is the honest label for a synthetic
                    // position. Requires the app to hold the mock-location app-op:
                    //   adb shell appops set com.jeffers.phonediary android:mock_location allow
                    ACTION_LOCATION -> {
                        val latitude = intent.getStringExtra("lat")?.toDoubleOrNull()
                        val longitude = intent.getStringExtra("lon")?.toDoubleOrNull()
                        if (latitude == null || longitude == null) {
                            Log.w(TAG, "location: need --es lat <deg> --es lon <deg>")
                            return@Thread
                        }
                        val accuracy = intent.getStringExtra("accuracy")?.toFloatOrNull() ?: 8f
                        val provider = "pd_debug"

                        val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                        if (manager == null) {
                            Log.e(TAG, "location: no LocationManager")
                            return@Thread
                        }

                        val outcome =
                            runCatching {
                                if (provider !in manager.allProviders) {
                                    manager.addTestProvider(
                                        provider,
                                        false,
                                        false,
                                        false,
                                        false,
                                        true,
                                        true,
                                        true,
                                        ProviderProperties.POWER_USAGE_LOW,
                                        ProviderProperties.ACCURACY_FINE,
                                    )
                                }
                                manager.setTestProviderEnabled(provider, true)
                                val fix =
                                    Location(provider).apply {
                                        this.latitude = latitude
                                        this.longitude = longitude
                                        this.accuracy = accuracy
                                        time = System.currentTimeMillis()
                                        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                                    }
                                manager.setTestProviderLocation(provider, fix)
                            }

                        if (outcome.isFailure) {
                            Log.e(
                                TAG,
                                "location: could not place a fix (${outcome.exceptionOrNull()?.message}); " +
                                    "grant the app-op with: adb shell appops set com.jeffers.phonediary " +
                                    "android:mock_location allow",
                            )
                            return@Thread
                        }

                        // The platform does not always publish a test location to
                        // readers in the same instant it is written, and the sync worker
                        // reads immediately. Wait until the fix is actually readable, so
                        // a null sample means "the phone has no position" rather than "the
                        // test fired 60ms too early".
                        var readable = false
                        repeat(10) { attempt ->
                            if (!readable) {
                                readable = runCatching {
                                    manager.getLastKnownLocation(provider)
                                }.getOrNull() != null
                                if (!readable) Thread.sleep(200L * (attempt + 1))
                            }
                        }
                        if (!readable) {
                            Log.w(TAG, "location: fix written but not yet readable; syncing anyway")
                        }

                        // The Waydroid image accepts a mock fix (dumpsys shows it) but
                        // delivers nothing to the requesting app: getLastKnownLocation is
                        // null and updates never arrive, so no code path on this image
                        // can obtain a position. `--ez synthetic true` skips the platform
                        // read and enqueues the sample the collector would have built,
                        // through the real EventStore and the real sync, so the rest of
                        // the pipeline can still be verified. Rows it produces are marked
                        // source=debug_synthetic and is_mocked=true, so they can never be
                        // mistaken for a real fix.
                        val synthetic = intent.getBooleanExtra("synthetic", false)
                        if (synthetic) {
                            val sample =
                                LocationPrecision.sample(
                                    latitude = latitude,
                                    longitude = longitude,
                                    accuracy = accuracy,
                                    provider = "debug_synthetic",
                                    precise = false,
                                    mocked = true,
                                )
                            EventStore(appContext).append(
                                DeviceEvent(
                                    eventId =
                                        java.util.UUID
                                            .randomUUID()
                                            .toString(),
                                    eventType = "LOCATION_SAMPLE",
                                    observedAt =
                                        java.time.Instant
                                            .now()
                                            .toString(),
                                    source = "debug_synthetic",
                                    consentCategory = "location",
                                    payload = LocationCollector.payloadOf(sample),
                                ),
                            )
                            Log.i(
                                TAG,
                                "location: synthetic sample queued (${sample.latitude},${sample.longitude} " +
                                    "±${sample.accuracyMetres}m precision=${sample.precision}); syncing",
                            )
                            SyncScheduler.syncNow(appContext)
                            return@Thread
                        }

                        // The sync worker samples on an interval; clearing the stamp makes
                        // the next cycle due now, which is what a test wants and a real
                        // phone never needs.
                        appContext
                            .getSharedPreferences("location", 0)
                            .edit()
                            .putLong("last_sample_ms", 0L)
                            .apply()

                        Log.i(TAG, "location: fix placed at $latitude,$longitude ±${accuracy}m; syncing")
                        SyncScheduler.syncNow(appContext)
                    }

                    ACTION_EVENTS -> {
                        val store = EventStore(appContext)
                        Log.i(TAG, "events queued: ${store.size()}")
                    }

                    // Proves the Keystore round trip on the device: the stored
                    // key must be unwrappable, must sign, and must not appear in
                    // the file as plaintext.
                    ACTION_SELFTEST -> {
                        val store = DeviceStore(appContext)
                        val enrollment = store.load()
                        if (enrollment == null) {
                            Log.e(TAG, "selftest: not enrolled")
                            return@Thread
                        }

                        val raw = File(appContext.noBackupFilesDir, "device.json").readText()
                        val plaintextOnDisk = raw.contains("\"privateKeyPkcs8Base64\":\"")

                        val privateKey = EnrollmentService.privateKeyOf(enrollment)
                        val message = "selftest".toByteArray()
                        val signature =
                            Ed25519.signature().run {
                                initSign(privateKey)
                                update(message)
                                sign()
                            }
                        val verified = PolicyVerifier.verify(enrollment.publicKeyPem, message, signature)

                        Log.i(
                            TAG,
                            "selftest: unwrap=ok sign=${signature.size}B verify=$verified " +
                                "plaintext_on_disk=$plaintextOnDisk vault=${DeviceKeyVault.isAvailable()}",
                        )
                    }
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        private const val TAG = "PD_DEBUG"
        const val ACTION_PAIR = "com.jeffers.phonediary.DEBUG_PAIR"
        const val ACTION_SYNC = "com.jeffers.phonediary.DEBUG_SYNC"
        const val ACTION_SELFTEST = "com.jeffers.phonediary.DEBUG_SELFTEST"
        const val ACTION_CONSENT = "com.jeffers.phonediary.DEBUG_CONSENT"
        const val ACTION_EVENTS = "com.jeffers.phonediary.DEBUG_EVENTS"
        const val ACTION_LOCATION = "com.jeffers.phonediary.DEBUG_LOCATION"
    }
}
