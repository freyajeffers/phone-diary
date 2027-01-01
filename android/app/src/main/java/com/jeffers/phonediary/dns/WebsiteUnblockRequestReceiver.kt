package com.jeffers.phonediary.dns

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.WebFilterPolicy
import java.util.concurrent.Executors

/**
 * Unexported receiver invoked by the "Request access" action on a blocked-domain notification.
 *
 * Submits `rpc_request_website_unblock_v1` off the main thread using the device's own session
 * and updates the notification so the child knows their request reached the parent queue.
 */
class WebsiteUnblockRequestReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent?,
    ) {
        if (intent?.action != ACTION_REQUEST_UNBLOCK) return
        val rawDomain = intent.getStringExtra(EXTRA_DOMAIN) ?: return
        val domain = WebFilterPolicy.normalizeDomain(rawDomain)
        if (!WebFilterPolicy.isValidDomain(domain)) return
        val reason = intent.getStringExtra(EXTRA_REASON)

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        EXECUTOR.execute {
            try {
                submitRequest(appContext, domain, reason)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun submitRequest(
        context: Context,
        domain: String,
        reason: String?,
    ) {
        val enrollment = DeviceStore(context).load() ?: return
        val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
        api.restoreSession(enrollment.toSession())
        val note = reason?.let { "Blocked ($it)" }
        runCatching {
            api.requestWebsiteUnblock(domain = domain, note = note)
            CaptureLog.forContext(context).record(
                "WEBSITE_UNBLOCK_REQUESTED",
                "Requested parent approval for $domain",
            )
            BlockedDomainNotifier.notifyRequestSent(context, domain, alreadyPending = false)
        }.onFailure { error ->
            if (error is ApiException && error.code == "CONFLICT_STATE") {
                BlockedDomainNotifier.notifyRequestSent(context, domain, alreadyPending = true)
            } else {
                Log.w(TAG, "website unblock request failed for $domain", error)
            }
        }
    }

    companion object {
        const val ACTION_REQUEST_UNBLOCK = "com.jeffers.phonediary.action.REQUEST_WEBSITE_UNBLOCK"
        const val EXTRA_DOMAIN = "domain"
        const val EXTRA_REASON = "reason"
        private const val TAG = "WebsiteUnblockReceiver"
        private val EXECUTOR = Executors.newSingleThreadExecutor()
    }
}
