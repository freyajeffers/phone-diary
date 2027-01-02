package com.jeffers.phonediary.comms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.guard.CommsObserverHost

/**
 * Registers the system content observers so an SMS, MMS, or call is captured as it lands,
 * rather than waiting for the next 15-minute sync window to find it deleted (R7-06).
 *
 * The collectors themselves check permission, policy, consent and the emergency-stop gate on
 * every change; this host only owns the observer threads and their lifetime. Registration is
 * attempted on service connect and again on each guard tick, because a permission granted
 * after the service started would otherwise never be observed.
 */
class AndroidCommsObservers : CommsObserverHost {
    private var sms: SmsLogCollector.ObserverHandle? = null
    private var mms: MmsLogCollector.ObserverHandle? = null
    private var calls: CallLogCollector.ObserverHandle? = null

    @Synchronized
    override fun start(context: Context) {
        val appContext = context.applicationContext
        if (sms == null) sms = SmsLogCollector.registerObserver(appContext)
        if (mms == null) mms = MmsLogCollector.registerObserver(appContext)
        reconcileCallLogObserver(appContext)
    }

    @Synchronized
    override fun stop(context: Context) {
        val appContext = context.applicationContext
        sms?.let { handle ->
            releaseObserver(appContext, handle.observer, handle.thread)
        }
        mms?.let { handle ->
            releaseObserver(appContext, handle.observer, handle.thread)
        }
        calls?.let { handle ->
            releaseObserver(appContext, handle.observer, handle.thread)
        }
        sms = null
        mms = null
        calls = null
    }

    /**
     * Reconciles the call observer on every guard lifecycle tick so a permission grant is picked
     * up without restarting the service, while a later revocation tears down the old observer.
     */
    private fun reconcileCallLogObserver(context: Context) {
        val hasPermission =
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
                PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            calls?.let { handle ->
                releaseObserver(context, handle.observer, handle.thread)
            }
            calls = null
            return
        }
        if (calls == null) calls = CallLogCollector.registerObserver(context)
    }

    /** Always stops the worker even if the resolver has already forgotten the observer. */
    private fun releaseObserver(
        context: Context,
        observer: ContentObserver,
        thread: HandlerThread,
    ) {
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        runCatching { thread.quitSafely() }
    }
}
