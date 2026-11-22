package com.jeffers.phonediary.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jeffers.phonediary.data.EnrollmentService
import com.jeffers.phonediary.sync.SyncScheduler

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
    }
}
