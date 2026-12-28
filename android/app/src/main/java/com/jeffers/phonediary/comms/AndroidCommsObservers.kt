package com.jeffers.phonediary.comms

import android.content.Context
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
        if (calls == null) calls = CallLogCollector.registerObserver(appContext)
    }

    @Synchronized
    override fun stop(context: Context) {
        val appContext = context.applicationContext
        sms?.let { handle ->
            runCatching {
                appContext.contentResolver.unregisterContentObserver(handle.observer)
                handle.thread.quitSafely()
            }
        }
        mms?.let { handle ->
            runCatching {
                appContext.contentResolver.unregisterContentObserver(handle.observer)
                handle.thread.quitSafely()
            }
        }
        calls?.let { handle ->
            runCatching {
                appContext.contentResolver.unregisterContentObserver(handle.observer)
                handle.thread.quitSafely()
            }
        }
        sms = null
        mms = null
        calls = null
    }
}
