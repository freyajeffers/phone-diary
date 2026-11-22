package com.jeffers.phonediary.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.EnrollmentService
import com.jeffers.phonediary.security.DeviceKeyVault
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.notifications.ConsentStore
import com.jeffers.phonediary.notifications.EventStore
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.security.PolicyVerifier
import com.jeffers.phonediary.sync.SyncScheduler
import java.io.File
import kotlinx.serialization.json.put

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
 */
class DebugPairReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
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

                    // Toggles notification-text consent the way the UI does:
                    // locally first, then recorded on the server.
                    ACTION_CONSENT -> {
                        val enabled = intent.getBooleanExtra("enabled", false)
                        ConsentStore(appContext).setNotificationText(enabled)

                        val store = DeviceStore(appContext)
                        val enrollment = store.load()
                        if (enrollment == null) {
                            Log.w(TAG, "consent: stored locally, but not enrolled so not recorded server-side")
                            return@Thread
                        }

                        val result = runCatching {
                            val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
                            api.restoreSession(enrollment.toSession())
                            api.rpc(
                                "rpc_record_consent_v1",
                                kotlinx.serialization.json.buildJsonObject {
                                    put("p_category", "notification_text")
                                    put("p_enabled", enabled)
                                    put("p_disclosure_version", 1)
                                    put("p_source", "settings")
                                },
                            )
                        }
                        Log.i(TAG, "consent: enabled=$enabled server=${result.getOrNull() ?: result.exceptionOrNull()}")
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
                        val signature = Ed25519.signature().run {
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
    }
}
